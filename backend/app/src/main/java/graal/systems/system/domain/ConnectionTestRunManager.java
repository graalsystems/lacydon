package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.ConnectionTestRuns;
import graal.systems.system.DataConnection;
import graal.systems.system.Infrastructure;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Project;
import graal.systems.system.RunStatuses;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.port.ConnectionTestRunInputPort;
import graal.systems.system.port.JobManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Comparator;

/**
 * Le test d'une connexion {@code http} par un run ÉPHÉMÈRE dans {@code graal-run} (ADR 0071, addendum du
 * 2026-11-04) : graal-api garde zéro sortie Internet générique, le run joint la seule destination de la connexion
 * par la CiliumNetworkPolicy FQDN de son run ({@link graal.systems.system.RunConnections}).
 *
 * <ol>
 *   <li>Le job {@code system} du test du projet ({@link ConnectionTestRuns#JOB_NAME}, hors des listes) est
 *       retrouvé, ou créé une fois par le chemin ordinaire ({@code JobManager.createJob} : quota de jobs).</li>
 *   <li>Le run part par le chemin ordinaire ({@code createRunForJob} : {@code /infrastructure/read},
 *       {@code /run/create}, quotas des runs, egress), avec {@link ConnectionTestRuns.Launch} dans le contexte
 *       Reactor : {@code JobManager} remplace le job par sa forme canonique (seule la connexion testée est
 *       citée), l'ordonnanceur rend le {@code run.sh} de la sonde et pose le secret au Secret du run.</li>
 *   <li>graal-api attend au plus {@code timeout} que le run range son résultat (relu en base, quelle que soit
 *       la réplique qui observe le run), puis rend un {@link ConnectionTestResult} à message FIXE. Délai dépassé :
 *       {@code ok=false}.</li>
 *   <li>Revue sécurité de K4 (2026-11-25) : l'attente finie (résultat, délai dépassé, erreur ou appelant parti), le
 *       run est ARRÊTÉ, détaché de la réponse — fini, ses objets sont supprimés (le Job, et avec lui, par
 *       {@code ownerReference}, le Secret du run qui porte la keytab ou le secret de la sonde) ; encore en cours, il
 *       est tué ({@code killed}). Un seul test en vol par connexion : un second rend 429
 *       {@code CONNECTION_TEST_IN_PROGRESS} (en mémoire sur la réplique, et en base : un run de test de la connexion
 *       non terminé, plus jeune que l'échéance du job).</li>
 *   <li>Revue sécurité de K2/K4 (2026-11-25, mineur 1) : la clé du verrou est l'IDENTITÉ Kerberos que la connexion
 *       désigne, sinon la connexion ({@link ConnectionTestRuns#lockKey}, posée dans les métadonnées du run) ; le contrôle
 *       en base et la création du run tiennent dans UNE transaction sous {@code pg_try_advisory_xact_lock}
 *       (locataire, clé) : une autre réplique qui teste en même temps trouve le verrou pris (429), ou, après le commit,
 *       le run. La création n'est plus annulable par l'appelant : parti, elle va à son terme, et l'arrêt du run est
 *       BRANCHÉ dès que le run existe ({@link StopOnce}) — un appelant parti pendant {@code createRunForJob} ne laisse
 *       plus de run orphelin avec sa keytab ou son mot de passe.</li>
 * </ol>
 * <p>L'infrastructure du run : {@code graal.connections.test-in-run.infrastructure-id}, sinon la première
 * infrastructure FIABLE et Kubernetes que le locataire voit (globales d'abord) et qui admet le type d'instance ;
 * aucune → 501 {@value #NO_INFRASTRUCTURE}.</p>
 */
@Slf4j
@Service
public class ConnectionTestRunManager implements ConnectionTestRunInputPort {

    /** La fonction que nomme le 501 quand aucune infrastructure ne peut porter le run du test. */
    static final String NO_INFRASTRUCTURE = "connection-test/infrastructure";

    private final JobRepositoryAdapter jobRepositoryAdapter;
    private final InfrastructureRepositoryAdapter infrastructureRepositoryAdapter;
    private final ObjectProvider<JobManagerInputPort> jobs;
    private final boolean enabled;
    private final Duration timeout;
    private final Duration pollInterval;
    private final String infrastructureId;
    private final String instanceType;
    private final long jobTimeoutSeconds;
    /** Les tests en vol sur cette réplique : {@code <locataire>/<clé du verrou>} ({@link ConnectionTestRuns#lockKey}). */
    private final java.util.Set<String> inFlight = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Le délai de {@code Retry-After} du 429 {@code CONNECTION_TEST_IN_PROGRESS}. */
    static final int IN_PROGRESS_RETRY_AFTER_SECONDS = 30;

    /** Borne de l'arrêt détaché du run de test. */
    static final Duration STOP_TIMEOUT = Duration.ofSeconds(60);

    /** L'heure des contrôles ; réglable par les tests. */
    java.time.Clock clock = java.time.Clock.systemUTC();

    /** L'ordonnanceur, pour supprimer les objets d'un run de test fini ; par setter (les tests construisent à la main). */
    private ObjectProvider<graal.systems.system.adapter.JobSchedulerAdapter> schedulers;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSchedulers(ObjectProvider<graal.systems.system.adapter.JobSchedulerAdapter> schedulers) {
        this.schedulers = schedulers;
    }

    /**
     * La transaction du contrôle en base et de la création du run (revue K2/K4, mineur 1) ; par setter (les tests
     * construisent à la main, sans base : pas de transaction, le verrou du dépôt simulé fait foi).
     */
    private org.springframework.transaction.ReactiveTransactionManager transactionManager;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTransactionManager(org.springframework.transaction.ReactiveTransactionManager transactionManager) {
        this.transactionManager = transactionManager;
    }

    /** L'origine de Keycloak, pour l'identité système du locataire qui arrête le run. */
    private String issuers;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setIssuers(@Value("${keycloak.issuers:}") String issuers) {
        this.issuers = issuers;
    }

    public ConnectionTestRunManager(JobRepositoryAdapter jobRepositoryAdapter,
                                    InfrastructureRepositoryAdapter infrastructureRepositoryAdapter,
                                    ObjectProvider<JobManagerInputPort> jobs,
                                    @Value("${graal.connections.test-in-run.enabled:false}") boolean enabled,
                                    @Value("${graal.connections.test-in-run.timeout:PT45S}") Duration timeout,
                                    @Value("${graal.connections.test-in-run.poll-interval:PT1S}") Duration pollInterval,
                                    @Value("${graal.connections.test-in-run.infrastructure-id:}") String infrastructureId,
                                    @Value("${graal.connections.test-in-run.instance-type:Standard_General_G0_v1}") String instanceType,
                                    @Value("${graal.connections.test-in-run.job-timeout-seconds:120}") long jobTimeoutSeconds) {
        this.jobRepositoryAdapter = jobRepositoryAdapter;
        this.infrastructureRepositoryAdapter = infrastructureRepositoryAdapter;
        this.jobs = jobs;
        this.enabled = enabled;
        if (timeout == null || timeout.isNegative() || timeout.isZero()) {
            throw new IllegalStateException("graal.connections.test-in-run.timeout must be a positive duration (GRAAL_CONNECTIONS_TEST_IN_RUN_TIMEOUT)");
        }
        this.timeout = timeout;
        this.pollInterval = pollInterval == null || pollInterval.isNegative() || pollInterval.isZero() ? Duration.ofSeconds(1) : pollInterval;
        this.infrastructureId = StringUtils.trimToEmpty(infrastructureId);
        this.instanceType = instanceType;
        this.jobTimeoutSeconds = Math.max(30, jobTimeoutSeconds);
    }

    /**
     * ADR 0114, lot K4 : l'attente d'un test KERBÉRISÉ ({@code graal.connections.test-in-run.kerberos-timeout},
     * PT55S : sous les 60 s du contrôleur NGINX de l'ingress) — pod, {@code kinit}, puis un client JVM.
     */
    private Duration kerberosTimeout = Duration.ofSeconds(55);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setKerberosTimeout(@Value("${graal.connections.test-in-run.kerberos-timeout:PT55S}") Duration kerberosTimeout) {
        if (kerberosTimeout == null || kerberosTimeout.isNegative() || kerberosTimeout.isZero()) {
            throw new IllegalStateException("graal.connections.test-in-run.kerberos-timeout must be a positive duration "
                    + "(GRAAL_CONNECTIONS_TEST_IN_RUN_KERBEROS_TIMEOUT)");
        }
        this.kerberosTimeout = kerberosTimeout;
    }

    @Override
    public boolean enabled() {
        return this.enabled;
    }

    @Override
    public Mono<ConnectionTestResult> test(Tenant tenant, Project project, DataConnection connection, String secret) {
        return test(tenant, project, connection, secret, null);
    }

    @Override
    public Mono<ConnectionTestResult> test(Tenant tenant, Project project, DataConnection connection, String secret, String infrastructureId) {
        String key = tenant.getId() + "/" + ConnectionTestRuns.lockKey(connection);
        return Mono.defer(() -> {
            if (!this.inFlight.add(key)) {
                return Mono.error(inProgress(connection));
            }
            // La place est rendue AVANT que l'appelant reçoive le résultat (doFinally passerait après : un second test
            // lancé aussitôt la réponse reçue tomberait encore sur elle).
            return launch(tenant, project, connection, secret, infrastructureId)
                    .doOnSuccess(result -> this.inFlight.remove(key))
                    .doOnError(error -> this.inFlight.remove(key))
                    .doOnCancel(() -> this.inFlight.remove(key));
        });
    }

    private Mono<ConnectionTestResult> launch(Tenant tenant, Project project, DataConnection connection, String secret, String infrastructureId) {
        long start = System.nanoTime();
        JobManagerInputPort jobManager = this.jobs.getObject();
        ConnectionTestRuns.Launch launch = new ConnectionTestRuns.Launch(connection, secret, this.instanceType, this.jobTimeoutSeconds);
        // ADR 0114, K4 : un run Kerberos démarre un client JVM (hdfs, Spark, outils Kafka) après kinit : son propre délai.
        Duration wait = ConnectionTestRuns.kerberos(connection) ? this.kerberosTimeout : this.timeout;
        Mono<String> where = StringUtils.isNotBlank(infrastructureId) ? Mono.just(infrastructureId.strip()) : infrastructure(tenant);
        return where
                .flatMap(infrastructure -> testJob(tenant, project, jobManager)
                        .flatMap(job -> {
                            String lockKey = ConnectionTestRuns.lockKey(connection);
                            JobRun run = new JobRun();
                            run.setInfrastructureId(infrastructure);
                            run.setName("Test de connexion " + StringUtils.defaultIfBlank(connection.getName(), connection.getId()));
                            run.setDescription("Test de la connexion " + connection.getId() + " depuis graal-run");
                            Metadata metadata = new Metadata();
                            metadata.set(ConnectionTestRuns.RUN_MARKER, connection.getId());
                            metadata.set(ConnectionTestRuns.RUN_LOCK, lockKey);
                            run.setMetadata(metadata);
                            // Revue K2/K4, mineur 1 : verrou (locataire, clé), runs en cours et écriture du run dans UNE
                            // transaction — le run n'est visible des autres répliques qu'au commit, le verrou les arrête avant.
                            Mono<JobRun> create = this.jobRepositoryAdapter.tryLockConnectionTest(tenant, lockKey)
                                    .defaultIfEmpty(false)
                                    .flatMap(locked -> locked
                                            ? refuseIfRunning(tenant, job, connection, lockKey).thenReturn(true)
                                            : Mono.<Boolean>error(inProgress(connection)))
                                    .flatMap(ignored -> jobManager.createRunForJob(tenant, job.getId(), run))
                                    .contextWrite(ctx -> ctx.put(ConnectionTestRuns.Launch.class, launch));
                            if (this.transactionManager != null) {
                                create = org.springframework.transaction.reactive.TransactionalOperator.create(this.transactionManager)
                                        .transactional(create);
                            }
                            Mono<JobRun> creation = create;
                            return Mono.deferContextual(ctx -> {
                                StopOnce stopper = new StopOnce(tenant, job);
                                // Détachée de l'appelant (suppressCancel) : parti, la création va à son terme, et le run
                                // créé est arrêté dès qu'il existe si l'attente est déjà finie (appelant parti).
                                java.util.concurrent.CompletableFuture<JobRun> created = creation
                                        .doOnNext(r -> stopper.created(r.getId()))
                                        .contextWrite(ctx)
                                        .toFuture();
                                return Mono.fromFuture(created, true)
                                        .flatMap(started -> await(tenant, job.getId(), started.getId(), start, wait))
                                        // Résultat, délai dépassé, erreur ou appelant parti : le run s'arrête.
                                        .doFinally(stopper::finished);
                            });
                        }));
    }

    /**
     * L'arrêt d'un run de test, UNE fois, quand le run existe ET que l'attente est finie — dans n'importe quel ordre
     * (revue K2/K4, mineur 1 : l'appelant peut partir pendant {@code createRunForJob}, avant que le run n'existe).
     */
    final class StopOnce {
        private final Tenant tenant;
        private final Job job;
        private final java.util.concurrent.atomic.AtomicReference<String> runId = new java.util.concurrent.atomic.AtomicReference<>();
        private final java.util.concurrent.atomic.AtomicReference<reactor.core.publisher.SignalType> finished = new java.util.concurrent.atomic.AtomicReference<>();
        private final java.util.concurrent.atomic.AtomicBoolean stopped = new java.util.concurrent.atomic.AtomicBoolean();

        StopOnce(Tenant tenant, Job job) {
            this.tenant = tenant;
            this.job = job;
        }

        void created(String id) {
            this.runId.set(id);
            stopIfDue();
        }

        void finished(reactor.core.publisher.SignalType signal) {
            this.finished.set(signal);
            stopIfDue();
        }

        private void stopIfDue() {
            String id = this.runId.get();
            reactor.core.publisher.SignalType signal = this.finished.get();
            if (id != null && signal != null && this.stopped.compareAndSet(false, true)) {
                stopDetached(this.tenant, this.job, id, signal);
            }
        }
    }

    /** 429 nommé : un test de cette connexion est déjà en vol. */
    private static graal.systems.core.TooManyRequestsException inProgress(DataConnection connection) {
        return new graal.systems.core.TooManyRequestsException(graal.systems.system.StandardErrorCodes.CONNECTION_TEST_IN_PROGRESS
                .getError(connection.getId(), IN_PROGRESS_RETRY_AFTER_SECONDS), IN_PROGRESS_RETRY_AFTER_SECONDS);
    }

    /**
     * Un run de test de la MÊME clé (identité Kerberos ou connexion ; un run d'avant la clé : la même connexion) non
     * terminé, plus jeune que l'échéance du job (au-delà, son statut n'est plus qu'un reste) : 429, quelle que soit la
     * réplique qui l'a lancé. Les connexions d'une identité sont de son projet, donc du même job de test.
     */
    private Mono<Void> refuseIfRunning(Tenant tenant, Job job, DataConnection connection, String lockKey) {
        java.time.Instant oldest = this.clock.instant().minusSeconds(this.jobTimeoutSeconds + 60);
        return this.jobRepositoryAdapter.findRunsByJobId(tenant, job)
                .filter(r -> r.getMetadata() != null && r.getMetadata().any().get(ConnectionTestRuns.RUN_MARKER) != null)
                .filter(r -> {
                    Object key = r.getMetadata().any().get(ConnectionTestRuns.RUN_LOCK);
                    return key == null ? connection.getId().equals(r.getMetadata().any().get(ConnectionTestRuns.RUN_MARKER))
                            : lockKey.equals(key);
                })
                .filter(r -> !RunStatuses.isTerminal(r.getStatus()))
                .filter(r -> r.getCreated() == null || r.getCreated().isAfter(oldest))
                .next()
                .flatMap(r -> Mono.<Void>error(inProgress(connection)));
    }

    /** {@link #stop}, détaché de la réponse et borné ; un échec est journalisé. */
    private void stopDetached(Tenant tenant, Job job, String runId, reactor.core.publisher.SignalType signal) {
        stop(tenant, job, runId)
                .timeout(STOP_TIMEOUT)
                .onErrorResume(e -> {
                    log.warn("Test de connexion : run {}/{} non arrêté ({}) — {}", job.getId(), runId, signal, e.toString());
                    return Mono.empty();
                })
                .subscribe();
    }

    /**
     * L'arrêt du run de test, sous l'identité SYSTÈME du locataire (le job {@code system} n'est pas celui de l'appelant) :
     * fini, ses objets Kubernetes sont supprimés (le Secret du run part avec son Job) ; encore en cours, il est tué par
     * le chemin d'un PATCH {@code killed} (ménage, usage, statut).
     */
    Mono<Void> stop(Tenant tenant, Job job, String runId) {
        JobManagerInputPort jobManager = this.jobs.getObject();
        graal.systems.system.adapter.JobSchedulerAdapter scheduler = this.schedulers == null ? null : this.schedulers.getIfAvailable();
        Mono<Void> stopping = this.jobRepositoryAdapter.findRunByJobIdAndRunId(tenant, job.getId(), runId)
                .flatMap(old -> {
                    if (RunStatuses.isTerminal(old.getStatus())) {
                        log.info("Test de connexion : run {}/{} fini ({}), objets supprimés", job.getId(), runId, old.getStatus());
                        return scheduler == null ? Mono.<Void>empty() : scheduler.cleanForRun(tenant, job, old);
                    }
                    log.info("Test de connexion : run {}/{} encore {} à la fin de l'attente, tué", job.getId(), runId, old.getStatus());
                    JobRun next = copy(old);
                    next.setStatus("killed");
                    return jobManager.updateRun(tenant, job, old, next).then();
                });
        return graal.systems.core.SystemAuthentications.runAsSystem(stopping, tenant.getId(), this.issuers);
    }

    private static JobRun copy(JobRun old) {
        JobRun next = new JobRun();
        next.setId(old.getId());
        next.setJobId(old.getJobId());
        next.setProjectId(old.getProjectId());
        next.setInfrastructureId(old.getInfrastructureId());
        next.setDeviceId(old.getDeviceId());
        next.setName(old.getName());
        next.setDescription(old.getDescription());
        next.setOwner(old.getOwner());
        next.setContinuous(old.isContinuous());
        next.setCreated(old.getCreated());
        next.setUpdated(old.getUpdated());
        next.setStatus(old.getStatus());
        next.setMetadata(old.getMetadata());
        next.setParameters(old.getParameters());
        return next;
    }

    /** Le résultat rangé par {@code EventManager}, ou la fin sans résultat ; au plus {@code timeout}. */
    Mono<ConnectionTestResult> await(Tenant tenant, String jobId, String runId, long start) {
        return await(tenant, jobId, runId, start, this.timeout);
    }

    /** Le même, au plus {@code wait}. */
    Mono<ConnectionTestResult> await(Tenant tenant, String jobId, String runId, long start, Duration wait) {
        // Banc K4 (2026-11-25) : le RunEventWatcher émettait `prestop` (statut terminal posé, sans fin) PUIS `complete`/`failed`
        // (journal, artefacts, raison Kerberos) ; un relevé tombé entre les deux rendait « ended without a result » (1 fois sur
        // 3 au banc), d'où une attente de 5 s après tout statut terminal sans résultat. Retirée le 2026-11-26 : le statut
        // terminal n'est plus écrit que par l'événement de fin, dans la même mise à jour que le résultat
        // (EventManager#statusOf, RunEventWatcher#STOPPING). Un run terminal sans résultat n'en aura plus.
        return Flux.interval(this.pollInterval, this.pollInterval)
                .concatMap(tick -> this.jobRepositoryAdapter.findRunByJobIdAndRunId(tenant, jobId, runId)
                        .onErrorResume(e -> {
                            log.warn("Test de connexion : run {} illisible ({})", runId, e.getClass().getSimpleName());
                            return Mono.empty();
                        }))
                .filter(run -> ConnectionTestRuns.resultOf(run).isPresent() || RunStatuses.isTerminal(run.getStatus()))
                .next()
                .map(run -> ConnectionTestRuns.resultOf(run)
                        .orElseGet(() -> ConnectionTestRuns.endedWithoutResult(run.getStatus(), elapsed(start))))
                .timeout(wait, Mono.fromSupplier(() -> {
                    log.info("Test de connexion : run {}/{} sans résultat après {}", jobId, runId, wait);
                    return ConnectionTestRuns.timedOut(wait, elapsed(start));
                }));
    }

    /** Le job du test du projet ; créé une fois (deux créations concurrentes : le plus ancien sert ensuite). */
    private Mono<Job> testJob(Tenant tenant, Project project, JobManagerInputPort jobManager) {
        return this.jobRepositoryAdapter.findSystemJobsByProjectAndName(tenant, project.getId(), ConnectionTestRuns.JOB_NAME)
                .filter(ConnectionTestRuns::isTestJob)
                .next()
                .switchIfEmpty(Mono.defer(() -> jobManager.createJob(tenant, project,
                        ConnectionTestRuns.newTestJob(this.instanceType, this.jobTimeoutSeconds))));
    }

    /** L'infrastructure du run du test (voir la Javadoc de la classe). */
    Mono<String> infrastructure(Tenant tenant) {
        if (!this.infrastructureId.isEmpty()) {
            return Mono.just(this.infrastructureId);
        }
        return this.infrastructureRepositoryAdapter.findInfrastructures(tenant)
                .filter(i -> i.isTrusted() && i.getTarget() instanceof KubernetesTarget)
                .filter(i -> i.getAllowedInstanceTypes() == null || i.getAllowedInstanceTypes().isEmpty()
                        || i.getAllowedInstanceTypes().contains(this.instanceType))
                .sort(Comparator.<Infrastructure, Boolean>comparing(i -> "private".equalsIgnoreCase(i.getType()))
                        .thenComparing(Infrastructure::getCreated, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(Infrastructure::getId, Comparator.nullsLast(Comparator.naturalOrder())))
                .next()
                .map(Infrastructure::getId)
                .switchIfEmpty(Mono.error(() -> new FeatureDisabledException(NO_INFRASTRUCTURE)));
    }

    private static long elapsed(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }
}

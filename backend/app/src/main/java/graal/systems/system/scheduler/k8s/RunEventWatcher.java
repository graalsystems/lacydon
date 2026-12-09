package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SystemAuthentications;
import graal.systems.system.Infrastructure;
import graal.systems.system.RunFailures;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.port.EventManagerInputPort;
import graal.systems.system.port.RunRetentionManagerInputPort;
import graal.systems.system.port.RunLogArchiveInputPort;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Metadata;
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.core.Utils;
import io.fabric8.kubernetes.api.model.Event;
import graal.systems.core.metrics.GraalMeter;
import io.micrometer.core.instrument.MeterRegistry;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.Watch;
import io.fabric8.kubernetes.client.Watcher;
import io.fabric8.kubernetes.client.WatcherException;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.ReplicaBus;
import jakarta.annotation.PreDestroy;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import java.util.concurrent.CopyOnWriteArrayList;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Le suivi des runs : les événements Kubernetes de {@code graal-run}, traduits en événements de run.
 *
 * <h2>Ce qui manquait</h2>
 * <p>Le legacy faisait ce travail dans une application à part, {@code system/jobs/kubernetes-tasks}
 * ({@code NotificationsCommand} + {@code EventWatcher}), qui rappelait l'API par Feign. Elle n'est
 * <strong>pas</strong> dans le monolithe ({@code app/pom.xml}, {@code WorkloadsModule}). Conséquence,
 * lue dans le code avant d'écrire cette classe : aucun {@code Event} n'était jamais créé, donc
 * {@code EventManager.createEvent} ne posait jamais le statut en base, donc aucun {@code Usage}
 * n'était écrit ({@code createInstanceUsage}), donc {@code GET /costs} restait vide. L'écran Run
 * s'en sortait par le sondage ({@code JobManager.fixMissingStatus} lit le Job k8s tant que le statut
 * est {@code unknown}) ; les coûts, non.</p>
 *
 * <h2>Ce que cette classe fait</h2>
 * <ol>
 *   <li>au démarrage puis toutes les {@code graal.run.watcher.rescan-seconds}, elle relit les
 *       {@link Infrastructure}s du locataire plateforme ({@code graal-admin}) dont la cible est
 *       Kubernetes, et ouvre <strong>un watch par cible</strong> sur les événements du namespace
 *       d'exécution (jamais du cluster entier : le Role {@code graal-scheduler} est borné à
 *       {@code graal-run}) ;</li>
 *   <li>elle traduit les événements exactement comme le faisait {@code EventWatcher} : Job
 *       {@code SuccessfulCreate} → {@code prestart/running}, Pod {@code Started container <clé>-driver}
 *       → {@code started/running}, Job {@code Completed} → {@code prestop/running} puis {@code complete},
 *       Job {@code Failed}/{@code BackoffLimitExceeded} → {@code prestop/running} puis {@code failed}. Depuis le
 *       2026-11-26, {@code prestop} ne pose plus le statut terminal ({@link #STOPPING}) : seul l'événement de fin le
 *       pose, avec les résultats lus AVANT lui ({@link #endJournal}) — un run n'est jamais {@code complete} sans les
 *       résultats qu'il a publiés ;</li>
 *   <li>elle les remet à {@link EventManagerInputPort} <strong>en mémoire</strong>, sous
 *       l'authentification système ({@link SystemAuthentications}) — pas par HTTP.</li>
 * </ol>
 *
 * <h2>Plusieurs répliques (audit R3.6)</h2>
 * <p>Un seul watcher ACTIF dans la flotte : celui de la réplique qui tient le verrou consultatif
 * PostgreSQL du suivi des runs ({@link LeaderElection}, {@code PostgresLeaderElection}). Les autres
 * n'ouvrent aucun watch, et ferment les leurs en perdant le verrou. Une réplique qui lance un run
 * sur une infrastructure que le leader ne suit pas encore ne l'ouvre pas elle-même : elle publie
 * l'identifiant sur {@link #CHANNEL} ({@link ReplicaBus}), et le leader relit ses infrastructures
 * sur-le-champ, sans attendre la relecture périodique. Au passage de relais, le nouveau leader ouvre
 * un watch sans {@code resourceVersion} : d'après la sémantique de l'API Kubernetes, il commence par
 * des {@code ADDED} synthétiques pour les événements encore présents (rétention des Events, 1 h par
 * défaut) — à vérifier sur un vrai cluster, ce n'est pas éprouvé par les tests.</p>
 *
 * <p>Seconde ligne, si deux leaders se chevauchaient un instant (coupure réseau du premier, voir
 * {@code PostgresLeaderElection}) : chaque événement est écrit par
 * {@code insert … on conflict on constraint event_3_constraint_1 do nothing returning *}, et
 * {@code EventManager.createEvent} ne pose le statut et n'écrit l'usage QUE si la ligne a été
 * insérée. Deux watchers qui voient le même événement Kubernetes (même objet, même type, même
 * {@code firstTimestamp}) n'écrivent qu'une fois.</p>
 */
@Slf4j
@Component
public class RunEventWatcher {

    private final KubernetesClientFactory kubernetesClientFactory;
    private final NamespaceUtils namespaceUtils;
    private final TenantRegistryAdapter tenantRegistryAdapter;
    private final InfrastructureRepositoryAdapter infrastructureRepositoryAdapter;
    private final EventManagerInputPort eventManagerInputPort;
    private final boolean enabled;
    private final boolean scanPlatformInfrastructures;
    private final long rescanSeconds;
    private final String issuerOrigin;

    /** La clé des résultats publiés par le run ({@link RunResults}), dans l'événement de fin puis dans le run. */
    public static final String RESULTS = "results";

    /**
     * Le statut que porte {@code prestop} : NON terminal (2026-11-26). Avant, {@code prestop} posait déjà {@code complete}
     * ou {@code failed}, et l'événement de fin, qui porte les résultats ({@code GRAAL_RUN_RESULTS}), les artefacts et la
     * raison d'un échec, n'arrivait qu'après la lecture du journal du pod : un client qui lisait le run au premier statut
     * terminal le trouvait sans {@code metadata.results} (1 fois sur 6 sur dev, {@code dev/smoke/k2-dev.sh}). Le statut
     * terminal n'est plus posé que par l'événement de fin, DANS la même écriture que ses résultats
     * ({@code EventManager#statusOf} tient la même règle pour toute source).
     */
    static final String STOPPING = "running";

    /**
     * Borne de l'attente des résultats à la fin d'un run ({@link #endJournal}) : seulement si le conteneur principal
     * tourne ENCORE quand le Job est dit fini (délai du Job dépassé, pod en cours d'arrêt), ou si son journal n'a pas pu
     * être lu. Un conteneur terminé qui n'a publié aucun résultat ne retarde rien. Visible pour les tests.
     */
    Duration resultsWait = Duration.ofSeconds(5);

    /** Le pas de cette attente. Visible pour les tests. */
    Duration resultsPoll = Duration.ofMillis(250);

    /** Le canal « relis tes infrastructures » vers le leader : charge utile = l'identifiant de l'infrastructure. */
    public static final String CHANNEL = "graal_run_watcher";

    private final LeaderElection leadership;
    private final ReplicaBus bus;
    private final Map<String, Thread> loops = new ConcurrentHashMap<>();
    /** La cible de chaque boucle : une autre cible (kubeconfig, contexte, namespace) rouvre le watch. */
    private final Map<String, KubernetesTarget> targets = new ConcurrentHashMap<>();

    /**
     * Ce qu'une boucle suit (2026-10-23) : l'infrastructure ou le device suivi, la cible, le namespace où
     * elle regarde, et le SEUL locataire
     * dont elle accepte les runs — {@code null} pour une infrastructure partagée (tous les locataires).
     * Une infrastructure privée ou un device ont un kubeconfig posé par leur locataire : un Job de leur
     * cluster qui porte les labels d'un autre locataire n'écrit rien chez cet autre locataire.
     */
    record Scope(String watchedId, KubernetesTarget target, String namespace, String owner) {
        boolean accepts(String tenantId) {
            return this.owner == null || this.owner.equals(tenantId);
        }
    }

    /** Aucun locataire : l'infrastructure n'existe plus. Une chaîne vide n'est l'identifiant d'aucun locataire. */
    static final String NOBODY = "";
    private final List<Disposable> subscriptions = new CopyOnWriteArrayList<>();
    private ScheduledExecutorService scheduler;

    /**
     * Les statuts d'un run encore EN COURS : son Job peut encore se terminer, et l'événement de fin
     * doit être vu par un watch.
     */
    static final List<String> IN_PROGRESS = List.of("unknown", "pending", "prestart", "started", "running", "prestop");

    /**
     * Facultatif (tests, contexte sans stockage des jobs) : sert à reprendre, au démarrage et à chaque
     * relecture, le suivi des infrastructures qui portent encore un run en cours — quel qu'en soit le
     * locataire. {@code @Lazy} : le dépôt des jobs ne doit pas entrer dans le cycle de construction.
     */
    private JobRepositoryAdapter jobRepositoryAdapter;

    @Autowired(required = false)
    public void setJobRepositoryAdapter(@Lazy JobRepositoryAdapter jobRepositoryAdapter) {
        this.jobRepositoryAdapter = jobRepositoryAdapter;
    }

    /** Borne du pull « transitoire » : après elle, un pod en ErrImagePull/ImagePullBackOff fait échouer le run. */
    private Duration imagePullGrace = Duration.ofSeconds(120);

    @Autowired(required = false)
    void setImagePullGraceSeconds(@Value("${graal.run.watcher.image-pull-grace-seconds:120}") long seconds) {
        this.imagePullGrace = Duration.ofSeconds(Math.max(0, seconds));
    }

    /** {@code graal.run.watcher.events} ; facultatif : les tests construisent ce watcher à la main. */
    private MeterRegistry meterRegistry = GraalMeter.noop();

    /** Les métriques du suivi : la jauge des watches ouvertes et le compteur des événements remis. */
    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
        GraalMeter.RUN_WATCHER_WATCHES.gauge(meterRegistry, this.loops, Map::size);
    }

    private void countEvent(String outcome) {
        GraalMeter.RUN_WATCHER_EVENTS.counter(this.meterRegistry, outcome).increment();
    }

    @Autowired
    public RunEventWatcher(KubernetesClientFactory kubernetesClientFactory,
                           NamespaceUtils namespaceUtils,
                           TenantRegistryAdapter tenantRegistryAdapter,
                           InfrastructureRepositoryAdapter infrastructureRepositoryAdapter,
                           EventManagerInputPort eventManagerInputPort,
                           LeaderElection runEventWatcherLeadership,
                           ReplicaBus replicaBus,
                           @Value("${graal.run.watcher.enabled:true}") boolean enabled,
                           @Value("${graal.run.watcher.rescan-seconds:60}") long rescanSeconds,
                           @Value("${keycloak.issuers:}") String issuers,
                           @Value("${graal.run.watcher.scan-platform-infrastructures:true}") boolean scanPlatformInfrastructures) {
        this.kubernetesClientFactory = kubernetesClientFactory;
        this.namespaceUtils = namespaceUtils;
        this.tenantRegistryAdapter = tenantRegistryAdapter;
        this.infrastructureRepositoryAdapter = infrastructureRepositoryAdapter;
        this.eventManagerInputPort = eventManagerInputPort;
        this.leadership = runEventWatcherLeadership;
        this.bus = replicaBus;
        this.enabled = enabled;
        this.scanPlatformInfrastructures = scanPlatformInfrastructures;
        this.rescanSeconds = Math.max(5, rescanSeconds);
        this.issuerOrigin = issuers;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!this.enabled) {
            log.warn("Watcher des runs COUPÉ (graal.run.watcher.enabled=false) : les statuts ne seront posés que par sondage, et aucun usage ne sera écrit");
            return;
        }
        if (!this.scanPlatformInfrastructures) {
            // Une SECONDE instance de graal-api sur la même base (poste local : une branche essayée à
            // côté de la pile partagée) ne doit pas doubler le watcher de la première sur les
            // infrastructures du locataire plateforme — deux watchers concurrents écriraient chacun
            // l'usage (voir le bandeau). Elle ne suit que les cibles de ses runs (ensureWatched) et
            // celles des runs encore en cours (reprise après redémarrage, resumeInFlight).
            log.warn("Watcher des runs : relecture des infrastructures du locataire plateforme COUPÉE "
                    + "(graal.run.watcher.scan-platform-infrastructures=false) — seules les cibles des runs lancés ici ou encore en cours sont suivies");
        }
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "graal-run-watcher-scan");
            t.setDaemon(true);
            return t;
        });
        this.scheduler.scheduleWithFixedDelay(this::rescan, 0, this.rescanSeconds, TimeUnit.SECONDS);
        // Leader : relire tout de suite. Plus leader : fermer ses watches, sans attendre le tour suivant.
        this.subscriptions.add(this.leadership.leadership()
                .subscribe(leader -> {
                    if (leader) {
                        submitRescan();
                    } else {
                        stopWatches();
                    }
                }));
        // Une autre réplique a lancé un run sur une infrastructure peut-être pas encore suivie.
        this.subscriptions.add(this.bus.listen(CHANNEL)
                .retryWhen(Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(1)).maxBackoff(Duration.ofSeconds(30)))
                .subscribe(infrastructureId -> {
                    if (this.leadership.isLeader()) {
                        submitRescan();
                    }
                }));
        log.info("Watcher des runs démarré : relecture des infrastructures toutes les {} s, leader élu par verrou PostgreSQL", this.rescanSeconds);
    }

    @PreDestroy
    public void stop() {
        this.subscriptions.forEach(Disposable::dispose);
        this.subscriptions.clear();
        if (this.scheduler != null) {
            this.scheduler.shutdownNow();
        }
        stopWatches();
    }

    private void submitRescan() {
        ScheduledExecutorService current = this.scheduler;
        if (current != null && !current.isShutdown()) {
            try {
                current.execute(this::rescan);
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
                // arrêt en cours
            }
        }
    }

    /** Ferme tous les watches de CETTE réplique (perte du verrou, arrêt). */
    private void stopWatches() {
        if (!this.loops.isEmpty()) {
            log.info("Watcher des runs : {} watch(es) fermé(s) — cette réplique n'est pas le leader", this.loops.size());
        }
        this.loops.keySet().forEach(id -> {
            Thread t = this.loops.remove(id);
            this.targets.remove(id);
            if (t != null) {
                t.interrupt();
            }
        });
    }

    /** Les infrastructures suivies par CETTE réplique. Visible pour les tests. */
    java.util.Set<String> watchedInfrastructures() {
        return java.util.Set.copyOf(this.loops.keySet());
    }

    /** Ouvre un watch pour chaque infrastructure Kubernetes du locataire plateforme pas encore suivie — sur le leader seul. */
    void rescan() {
        if (!this.leadership.isLeader()) {
            stopWatches();
            return;
        }
        if (this.scanPlatformInfrastructures) {
            watchPlatformInfrastructures();
        }
        resumeInFlight();
    }

    /**
     * Reprise après redémarrage (lot L06, 2026-10-11) : un run lancé AVANT le redémarrage, sur une
     * infrastructure d'un locataire (pas du locataire plateforme), n'était plus suivi tant qu'aucun
     * nouveau run n'y était lancé — son Job se terminait, aucun événement n'était vu, le run restait
     * {@code running}, et l'étape du workflow avec lui. Mesuré sur k3d le 2026-10-10
     * ({@code dev/smoke/orchestration.sh}, scénario {@code restart}) : run de job fini en 60 s, vu
     * {@code complete} 10 min plus tard, au premier run suivant sur la même infrastructure.
     * D'où : le leader suit aussi toute infrastructure qui porte un run encore en cours. Idempotent
     * ({@link #ensureWatched}) ; un événement vu deux fois n'est écrit qu'une fois (bandeau).
     */
    void resumeInFlight() {
        JobRepositoryAdapter runs = this.jobRepositoryAdapter;
        if (runs == null || !this.leadership.isLeader()) {
            return;
        }
        try {
            List<Tenant> tenants = this.tenantRegistryAdapter.findTenants().collectList().block(Duration.ofSeconds(30));
            for (Tenant tenant : tenants == null ? List.<Tenant>of() : tenants) {
                List<graal.systems.system.RunWithJob> inFlight = runs.findRunsOnInfrastructuresByStatuses(tenant, IN_PROGRESS)
                        .collectList()
                        .block(Duration.ofSeconds(30));
                inFlight = inFlight == null ? List.of() : inFlight;
                List<String> ids = inFlight.stream()
                        .map(r -> r.getRun().getInfrastructureId())
                        .filter(StringUtils::isNotBlank)
                        .distinct()
                        .filter(id -> !this.loops.containsKey(id))
                        .toList();
                for (String id : ids == null ? List.<String>of() : ids) {
                    // L'infrastructure du locataire, sinon une infrastructure partagée du locataire plateforme.
                    Infrastructure infrastructure = this.infrastructureRepositoryAdapter.findInfrastructureById(tenant, id)
                            .switchIfEmpty(Mono.defer(() -> this.tenantRegistryAdapter.findTenantById(SharedConstants.ADMIN_TENANT)
                                    .flatMap(admin -> this.infrastructureRepositoryAdapter.findInfrastructureById(admin, id))))
                            .block(Duration.ofSeconds(30));
                    if (infrastructure != null && infrastructure.getTarget() instanceof KubernetesTarget target) {
                        log.info("Watcher des runs : reprise du suivi de l'infrastructure {} ({}), un run y est encore en cours",
                                infrastructure.getName(), id);
                        ensureWatched(id, infrastructure.getName(), target);
                    }
                }
                reconcile(tenant, inFlight, Instant.now());
            }
        } catch (Exception e) {
            log.error("Reprise du suivi des runs en cours impossible : nouvel essai dans {} s", this.rescanSeconds, e);
        }
    }

    /** Les statuts qu'un run ne prend qu'APRÈS la création de son Job ({@code SuccessfulCreate} → {@code prestart}). */
    static final Set<String> JOB_CREATED = Set.of("prestart", "started", "running", "prestop");

    /** Le temps laissé à un événement en route avant de juger un run sur l'état de son Job. */
    static final Duration RECONCILE_GRACE = Duration.ofMinutes(5);

    /**
     * Un run encore {@code unknown} : son Job est créé (suspendu) pendant le lancement, qui dure quelques secondes,
     * et il n'en sort qu'au {@code SuccessfulCreate}. Toujours {@code unknown} et sans Job passé ce délai : le Job a
     * été supprimé avant de démarrer, ou le lancement s'est interrompu (réplique arrêtée) après l'écriture du run.
     */
    static final Duration LAUNCH_GRACE = Duration.ofMinutes(15);

    /**
     * Réconciliation (2026-10-27) : le suivi ne lit que les ÉVÉNEMENTS Kubernetes. Un Job supprimé hors de
     * graal (geste d'exploitation, ménage) n'en émet aucun, et un événement de fin manqué (leader absent plus
     * longtemps que la rétention des Events, 1 h) ne revient jamais : le run restait {@code running} pour
     * toujours, et son workflow refusait tout run suivant ({@code max_active_runs}, 409
     * {@code workflow_concurrency}) — mesuré sur dev le 2026-10-27 (lignage client360, Job supprimé).
     * À chaque relecture, pour un run de Job (ni continu, ni device) dont le Job a été créé et que rien n'a
     * touché depuis {@link #RECONCILE_GRACE} : Job terminé → la fin qu'il dit ({@link #processJob}) ; Job
     * absent → {@code failed}, nommé. Un Job encore actif ne change rien.
     */
    void reconcile(Tenant tenant, List<graal.systems.system.RunWithJob> inFlight, Instant now) {
        for (graal.systems.system.RunWithJob r : inFlight) {
            graal.systems.system.JobRun run = r.getRun();
            KubernetesTarget target = run == null ? null : this.targets.get(run.getInfrastructureId());
            if (target == null || !due(r, now)) {
                continue;
            }
            try {
                KubernetesClient client = this.kubernetesClientFactory.getKubernetesClientFromCache(target).block(Duration.ofSeconds(30));
                if (client == null) {
                    continue;
                }
                reconcile(client, this.namespaceUtils.getRunNamespace(null, target), tenant, run, now);
            } catch (RuntimeException e) {
                log.warn("Run {}/{} : état du Job non relu ({})", run.getJobId(), run.getId(), e.getMessage());
            }
        }
    }

    /**
     * Un run porté par un Job Kubernetes — ni continu (Deployment), ni device, ni SQL (exécuté par graal-api, sans
     * Job : {@code SqlJobRunner}) — dont le Job a été créé et que rien n'a touché depuis {@link #RECONCILE_GRACE},
     * ou encore {@code unknown} {@link #LAUNCH_GRACE} après sa création.
     */
    static boolean due(graal.systems.system.RunWithJob r, Instant now) {
        graal.systems.system.JobRun run = r.getRun();
        if (run == null || run.isContinuous() || StringUtils.isNotBlank(run.getDeviceId()) || run.getStatus() == null
                || (r.getJob() != null && r.getJob().getOptions() instanceof graal.systems.system.SqlOptions)) {
            return false;
        }
        String status = run.getStatus().toLowerCase(java.util.Locale.ROOT);
        if ("unknown".equals(status)) {
            return run.getCreated() != null && !run.getCreated().isAfter(now.minus(LAUNCH_GRACE));
        }
        Instant last = run.getUpdated() != null ? run.getUpdated() : run.getCreated();
        return JOB_CREATED.contains(status) && last != null && !last.isAfter(now.minus(RECONCILE_GRACE));
    }

    /** Un run, son Job relu dans {@code namespace}. Visible pour les tests. */
    void reconcile(KubernetesClient client, String namespace, Tenant tenant, graal.systems.system.JobRun run, Instant now) {
        String jobId = run.getJobId();
        String runId = run.getId();
        List<Job> jobs = client.batch().v1().jobs().inNamespace(namespace)
                .withLabels(Map.of(KubernetesUtils.JOB_ID, jobId, KubernetesUtils.RUN_ID, runId))
                .list().getItems().stream()
                .filter(j -> j.getMetadata().getLabels() != null && !j.getMetadata().getLabels().containsKey(SPARK_MEMBER)
                        && !j.getMetadata().getLabels().containsKey(YARN_SLOT))
                .toList();
        if (jobs.isEmpty()) {
            log.warn("Run {}/{} : son Job n'existe plus, aucun événement de fin vu — le run échoue", jobId, runId);
            emit(tenant.getId(), run.getProjectId(), jobId, runId, "prestop", "Cleaning...", STOPPING, now, null);
            emit(tenant.getId(), run.getProjectId(), jobId, runId, "failed", "The run's Kubernetes Job no longer exists", "failed", now, null);
            deleteRunConfigMaps(client, namespace, tenant.getId(), jobId, runId);
            deleteKerberosCredentials(client, namespace, tenant.getId(), jobId, runId);
            deleteRunCompanions(client, namespace, tenant.getId(), jobId, runId);
            return;
        }
        Job job = jobs.get(0);
        String reason = null;
        Instant at = now;
        if (job.getStatus() != null && job.getStatus().getConditions() != null) {
            for (var condition : job.getStatus().getConditions()) {
                if ("True".equalsIgnoreCase(condition.getStatus()) && ("Complete".equals(condition.getType()) || "Failed".equals(condition.getType()))) {
                    reason = "Complete".equals(condition.getType()) ? "Completed" : "Failed";
                    if (condition.getLastTransitionTime() != null) {
                        at = OffsetDateTime.parse(condition.getLastTransitionTime(), DateTimeFormatter.ISO_DATE_TIME).toInstant();
                    }
                }
            }
        }
        Map<String, String> labels = new java.util.HashMap<>(job.getMetadata().getLabels());
        if (reason == null && tenant.getId().equals(KubernetesUtils.tenantOf(labels)) && driverStarted(client, namespace, runId)) {
            // Rattrapage (contre-revue sécurité du 2026-11-23, n° 7) : l'événement « Started container <clé>-driver » perdu
            // (watch relancé, changement de leader) laisserait les membres retenus jusqu'à l'échéance. Idempotent.
            releaseKerberosGate(client, namespace, tenant.getId(), jobId, runId);
        }
        if (reason == null || !tenant.getId().equals(KubernetesUtils.tenantOf(labels))) {
            return;
        }
        log.warn("Run {}/{} : Job terminé ({}) sans événement de fin vu — fin reprise de son état", jobId, runId, reason);
        if (StringUtils.isNotBlank(run.getProjectId())) {
            labels.put(KubernetesUtils.PROJECT_ID, run.getProjectId());
            labels.put(KubernetesUtils.TRUST_PROJECT, run.getProjectId());
        }
        processJob(client, namespace, labels, reason, at);
    }

    private void watchPlatformInfrastructures() {
        try {
            Tenant admin = this.tenantRegistryAdapter.findTenantById(SharedConstants.ADMIN_TENANT)
                    .block(Duration.ofSeconds(30));
            if (admin == null) {
                log.warn("Locataire {} introuvable : aucun watch ouvert", SharedConstants.ADMIN_TENANT);
                return;
            }
            List<Infrastructure> infrastructures = this.infrastructureRepositoryAdapter.findInfrastructures(admin)
                    .filter(i -> i.getTarget() instanceof KubernetesTarget)
                    .collectList()
                    .block(Duration.ofSeconds(30));
            if (infrastructures == null) {
                return;
            }
            for (Infrastructure infrastructure : infrastructures) {
                ensureWatched(infrastructure.getId(), infrastructure.getName(),
                        (KubernetesTarget) infrastructure.getTarget());
            }
        } catch (Exception e) {
            log.error("Relecture des infrastructures impossible : nouvel essai dans {} s", this.rescanSeconds, e);
        }
    }

    /**
     * S'assure qu'une infrastructure est suivie, <strong>sans attendre la prochaine relecture</strong>.
     *
     * <p>Appelée par {@link KubernetesJobSchedulerAdapter#run} : une infrastructure créée juste avant
     * le premier run n'était pas encore suivie, donc aucun événement n'était traité, donc aucun usage
     * n'était écrit et {@code GET /costs} restait vide — <strong>mesuré</strong> le 2026-09-26 par
     * {@code dev/smoke/smoke.sh --with-run} (R1 et R2 verts, R3 rouge) sur la topologie où graal-api
     * tourne hors du cluster. Le statut du run, lui, arrivait quand même : il vient du sondage du Job
     * ({@code JobManager#fixMissingStatus}). Une panne qui ne se voit que sur la facture.</p>
     */
    public void ensureWatched(String infrastructureId, String nom, KubernetesTarget target) {
        watch(infrastructureId, nom, target, null);
    }

    /**
     * Comme {@link #ensureWatched(String, String, KubernetesTarget)}, pour une cible dont le locataire
     * propriétaire est connu (un device) : seuls les runs de {@code ownerTenantId} y sont acceptés.
     */
    public void ensureWatched(String id, String nom, KubernetesTarget target, String ownerTenantId) {
        watch(id, nom, target, ownerTenantId == null ? NOBODY : ownerTenantId);
    }

    /** {@code explicitOwner} nul : une infrastructure, dont le dépôt dit le propriétaire. */
    private void watch(String infrastructureId, String nom, KubernetesTarget target, String explicitOwner) {
        if (!this.enabled || infrastructureId == null || target == null) {
            return;
        }
        if (!this.leadership.isLeader()) {
            // Pas le leader : on le prévient, c'est lui qui ouvre le watch (audit R3.6).
            if (!this.loops.containsKey(infrastructureId)) {
                this.bus.publish(CHANNEL, infrastructureId)
                        .subscribe(null, e -> log.warn("Leader du suivi des runs non prévenu pour {} : {} — relecture périodique dans {} s au plus",
                                infrastructureId, e.getMessage(), this.rescanSeconds));
            }
            return;
        }
        // La cible a changé depuis l'ouverture (PATCH du kubeconfig, du contexte ou du namespace) : la
        // boucle regardait l'ancien cluster ou l'ancien namespace, on la remplace.
        KubernetesTarget previous = this.targets.get(infrastructureId);
        if (previous != null && !previous.equals(target)) {
            Thread stale = this.loops.remove(infrastructureId);
            this.targets.remove(infrastructureId);
            if (stale != null) {
                stale.interrupt();
                log.info("Cible de {} ({}) changée : watch rouvert", nom, infrastructureId);
            }
        }
        Thread[] created = new Thread[1];
        this.loops.computeIfAbsent(infrastructureId, id -> {
            Thread t = new Thread(() -> loop(id, nom, target, explicitOwner), "graal-run-watcher-" + id);
            t.setDaemon(true);
            created[0] = t;
            this.targets.put(id, target);
            return t;
        });
        // Démarré APRÈS l'inscription : la boucle vérifie qu'elle est toujours la boucle inscrite.
        if (created[0] != null) {
            created[0].start();
            log.info("Watch ouvert pour l'infrastructure {} ({})", nom, infrastructureId);
        }
    }

    /** Toujours la boucle inscrite pour cette infrastructure, et pas interrompue. */
    private boolean active(String id) {
        return !Thread.currentThread().isInterrupted() && this.loops.get(id) == Thread.currentThread();
    }

    /** La boucle du legacy : un watch, on attend sa fermeture, on rouvre — tant qu'on est inscrit. */
    private void loop(String id, String nom, KubernetesTarget target, String explicitOwner) {
        while (active(id)) {
            CountDownLatch closed = new CountDownLatch(1);
            Watch watch = null;
            try {
                KubernetesClient client = this.kubernetesClientFactory.getKubernetesClientFromCache(target)
                        .block(Duration.ofSeconds(30));
                if (client == null) {
                    throw new IllegalStateException("aucun client Kubernetes pour la cible " + target.getMode());
                }
                // Le namespace d'exécution DE CETTE CIBLE (le sien, sinon graal.run.namespace), et LUI
                // SEUL : un watch cluster-wide serait un 403.
                String namespace = this.namespaceUtils.getRunNamespace(null, target);
                Scope scope = new Scope(id, target, namespace, explicitOwner != null ? explicitOwner : acceptedTenant(id));
                watch = client.v1().events().inNamespace(namespace).watch(new Watcher<>() {
                    @Override
                    public void eventReceived(Action action, Event event) {
                        try {
                            onEvent(client, event, scope);
                        } catch (Exception e) {
                            log.warn("Événement {}/{} non traité", event.getInvolvedObject().getKind(), event.getInvolvedObject().getName(), e);
                        }
                    }

                    @Override
                    public void onClose(WatcherException cause) {
                        log.warn("Watch fermé sur {} ({}) : reconnexion", nom, cause != null ? cause.getMessage() : "fermeture");
                        closed.countDown();
                    }
                });
                closed.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                log.error("Watch impossible sur l'infrastructure {} : nouvel essai dans 10 s", nom, e);
                try {
                    Thread.sleep(10_000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            } finally {
                if (watch != null) {
                    watch.close();
                }
            }
        }
    }

    /**
     * Les raisons d'événement d'un Job qui a échoué. {@code PodFailurePolicy} : un Job arrêté par une règle
     * {@code FailJob} de sa {@code podFailurePolicy} (graal-sas sort en 2 ou 3 : programme faux, pas de nouvel
     * essai) — Kubernetes n'émet alors ni {@code Failed} ni {@code BackoffLimitExceeded}, et le run restait
     * « running » pour toujours (mesuré sur dev le 2026-10-19).
     */
    static final Set<String> JOB_FAILURE_REASONS = Set.of("failed", "backofflimitexceeded", "deadlineexceeded",
            "podfailurepolicy");

    static boolean isJobFailure(String reason) {
        return reason != null && JOB_FAILURE_REASONS.contains(reason.toLowerCase(java.util.Locale.ROOT));
    }

    /** Label des Jobs de conteneurs YARN (mode réparti) : ils ne pilotent pas l'état du run. */
    static final String YARN_SLOT = "yarn_slot";

    /**
     * Le locataire dont une infrastructure accepte les runs : {@code null} pour une partagée (globale, ou du
     * locataire plateforme), le sien pour une privée, {@link #NOBODY} si elle n'existe plus.
     */
    String acceptedTenant(String infrastructureId) {
        Mono<String> owner = this.infrastructureRepositoryAdapter.findOwnerTenantId(infrastructureId);
        if (owner == null) {
            return null; // dépôt simulé sans réponse (tests construits à la main)
        }
        String found = owner.block(Duration.ofSeconds(30));
        if (found == null) {
            log.warn("Infrastructure {} introuvable : son watch n'accepte aucun run", infrastructureId);
            return NOBODY;
        }
        return StringUtils.isBlank(found) || SharedConstants.ADMIN_TENANT.equals(found) ? null : found;
    }

    /** Un événement Kubernetes du namespace d'exécution, sans cible connue. Visible pour les tests. */
    void onEvent(KubernetesClient client, Event event) {
        onEvent(client, event, null);
    }

    /** Un événement Kubernetes vu par le watch d'une cible ({@code scope}). Visible pour les tests. */
    void onEvent(KubernetesClient client, Event event, Scope scope) {
        if (event.getInvolvedObject() == null || StringUtils.isBlank(event.getInvolvedObject().getNamespace())
                || event.getFirstTimestamp() == null) {
            return;
        }
        String namespace = event.getInvolvedObject().getNamespace();
        boolean runNamespace = scope == null ? this.namespaceUtils.isRunNamespace(namespace)
                : this.namespaceUtils.isRunNamespace(namespace, scope.target());
        if (!runNamespace) {
            return;
        }
        String kind = event.getInvolvedObject().getKind();
        String name = event.getInvolvedObject().getName();
        String reason = event.getReason();
        Instant at = OffsetDateTime.parse(event.getFirstTimestamp(), DateTimeFormatter.ISO_DATE_TIME).toInstant();

        if ("Job".equalsIgnoreCase(kind)) {
            Job job = client.batch().v1().jobs().inNamespace(namespace).withName(name).get();
            if (job != null && job.getMetadata().getLabels() != null) {
                job.getMetadata().setLabels(new java.util.HashMap<>(job.getMetadata().getLabels()));
            }
            if (job == null || job.getMetadata().getLabels() == null || !accepts(scope, job.getMetadata().getLabels(), kind, name)
                    || !launchedHere(scope, job.getMetadata().getLabels(), kind, name)) {
                return;
            }
            processJob(client, namespace, job.getMetadata().getLabels(), reason, at);
        } else if ("Pod".equalsIgnoreCase(kind)) {
            Pod pod = client.pods().inNamespace(namespace).withName(name).get();
            if (pod != null && pod.getMetadata().getLabels() != null) {
                pod.getMetadata().setLabels(new java.util.HashMap<>(pod.getMetadata().getLabels()));
            }
            if (pod == null || pod.getMetadata().getLabels() == null || !accepts(scope, pod.getMetadata().getLabels(), kind, name)
                    || !launchedHere(scope, pod.getMetadata().getLabels(), kind, name)) {
                return;
            }
            processPod(client, namespace, pod, reason, event.getMessage(), at);
        }
    }

    /** Le locataire des labels est-il accepté par ce watch ? Sinon : ignoré, et dit en WARN. */
    private static boolean accepts(Scope scope, Map<String, String> labels, String kind, String name) {
        if (scope == null) {
            return true;
        }
        String tenantId = KubernetesUtils.tenantOf(labels);
        if (scope.accepts(tenantId)) {
            return true;
        }
        log.warn("Événement {}/{} ignoré : ses labels désignent le locataire {}, pas celui de la cible suivie", kind, name, tenantId);
        return false;
    }

    /**
     * Revue du 2026-10-24, point 4 : le run que désignent les labels a-t-il été lancé sur l'infrastructure (ou
     * le device) que CE watch suit ? Sinon un locataire forge, sur son cluster, les labels d'un run de son
     * locataire lancé AILLEURS, et en écrit le statut. Run introuvable : ignoré. Sans dépôt des jobs (tests
     * construits à la main) : pas de contrôle. Vérifié : le projet des labels devient celui du run (mutables ici).
     */
    private boolean launchedHere(Scope scope, Map<String, String> labels, String kind, String name) {
        JobRepositoryAdapter runs = this.jobRepositoryAdapter;
        if (scope == null || scope.watchedId() == null || runs == null) {
            return true;
        }
        String tenantId = KubernetesUtils.tenantOf(labels);
        String jobId = labels.get(KubernetesUtils.JOB_ID);
        String runId = labels.get(KubernetesUtils.RUN_ID);
        if (StringUtils.isAnyBlank(tenantId, jobId, runId)) {
            return true; // pas un run : les traitements l'ignorent d'eux-mêmes
        }
        Tenant tenant = this.tenantRegistryAdapter.findTenantById(tenantId).block(Duration.ofSeconds(30));
        graal.systems.system.JobRun run = tenant == null ? null
                : runs.findRunByJobIdAndRunId(tenant, jobId, runId).block(Duration.ofSeconds(30));
        if (run != null && (scope.watchedId().equals(run.getInfrastructureId()) || scope.watchedId().equals(run.getDeviceId()))) {
            // Contre-revue (H) : le projet écrit est celui du run EN BASE, jamais celui du label (forgeable).
            if (StringUtils.isNotBlank(run.getProjectId())) {
                labels.put(KubernetesUtils.PROJECT_ID, run.getProjectId());
                labels.put(KubernetesUtils.TRUST_PROJECT, run.getProjectId());
            }
            return true;
        }
        log.warn("Événement {}/{} ignoré : le run {} n'a pas été lancé sur {}, que ce watch suit", kind, name, runId, scope.watchedId());
        return false;
    }

    private void processJob(KubernetesClient client, String namespace, Map<String, String> labels, String reason, Instant at) {
        String tenantId = KubernetesUtils.tenantOf(labels);
        String projectId = KubernetesUtils.projectOf(labels);
        String jobId = labels.get(KubernetesUtils.JOB_ID);
        String runId = labels.get(KubernetesUtils.RUN_ID);
        if (StringUtils.isBlank(jobId) || StringUtils.isBlank(runId)) {
            return;
        }
        // Pont YARN, mode réparti (ADR 0054) : le Job d'un conteneur n'est pas le run ; seul le Job principal l'est.
        if (labels.containsKey(YARN_SLOT)) {
            return;
        }
        // Spark distribué (2026-10-10, ADR 0047) : le master et les workers sont des Jobs du MÊME run.
        // Leur création ou leur fin normale ne dit rien du run (c'est le driver qui décide) ; leur ÉCHEC
        // fait échouer le run, et le driver est arrêté (le GC emporte les autres membres avec lui).
        String member = labels.get(SPARK_MEMBER);
        if (member != null) {
            if (isJobFailure(reason)) {
                log.warn("Run {}/{} : le membre Spark {} a échoué ({}) : le run échoue", jobId, runId, member, reason);
                // Lot K1, seconde partie : un membre sans ticket Kerberos (son kinit) dit pourquoi, comme le driver.
                Optional<KerberosRunFailures.Failure> kerberos = kerberosFailure(client, namespace, runId);
                kerberos.ifPresent(f -> log.warn("Run {}/{} : échec Kerberos {} du membre Spark {} ({})", jobId, runId, f.code(), member, f.container()));
                emit(tenantId, projectId, jobId, runId, "prestop", "Spark " + member + " failed (" + reason + ")", STOPPING, at, null);
                // #1048 : un membre arrêté à l'échéance du run le dit, avec la durée maximale qui s'appliquait.
                Optional<Deadline> deadline = kerberos.isPresent() ? Optional.empty() : deadlineExceeded(client, namespace, jobId, runId, reason);
                emit(tenantId, projectId, jobId, runId, "failed",
                        kerberos.map(f -> "Spark " + member + " failed: " + f.eventMessage())
                                .or(() -> deadline.map(d -> "Spark " + member + " failed: " + d.eventMessage()))
                                .orElse("Spark " + member + " failed"),
                        "failed", at, null, kerberos.map(KerberosRunFailures.Failure::code).orElse(deadline.isPresent() ? RunFailures.DEADLINE_EXCEEDED : null),
                        deadline.map(Deadline::metadata).orElse(null));
                this.stoppedJournals.remove(runId);
                stopDriver(client, namespace, tenantId, jobId, runId);
            }
            return;
        }
        if ("SuccessfulCreate".equalsIgnoreCase(reason)) {
            emit(tenantId, projectId, jobId, runId, "prestart", "Preparing to start...", "running", at, null);
        } else if ("Completed".equalsIgnoreCase(reason)) {
            // L'ordre des écritures (2026-11-26) : prestop (statut NON terminal), journal lu, PUIS l'événement de fin qui pose
            // le statut terminal et les résultats dans la même mise à jour (EventManager, transitionRun).
            emit(tenantId, projectId, jobId, runId, "prestop", "Cleaning...", STOPPING, at, null);
            emit(tenantId, projectId, jobId, runId, "complete", "Done!", "complete", at, endJournal(client, namespace, jobId, runId));
            this.stoppedJournals.remove(runId);
            archiveLogs(tenantId, jobId, runId);
            deleteRunConfigMaps(client, namespace, tenantId, jobId, runId);
            deleteKerberosCredentials(client, namespace, tenantId, jobId, runId);
            deleteRunCompanions(client, namespace, tenantId, jobId, runId);
            deleteSparkMembers(client, namespace, tenantId, jobId, runId);
        } else if (isJobFailure(reason)) {
            // ADR 0114, K1 : un run sans ticket Kerberos (kinit) ou dont le renouvellement échoue (krb5-renew) dit pourquoi.
            Optional<KerberosRunFailures.Failure> kerberos = kerberosFailure(client, namespace, runId);
            kerberos.ifPresent(f -> log.warn("Run {}/{} : échec Kerberos {} ({})", jobId, runId, f.code(), f.container()));
            // #1048 : un Job arrêté à son échéance (activeDeadlineSeconds) le dit, avec la durée maximale qui s'appliquait,
            // au lieu de « Oups... » ; un agent distingue « coupé à la durée max » d'un échec de son code.
            Optional<Deadline> deadline = kerberos.isPresent() ? Optional.empty() : deadlineExceeded(client, namespace, jobId, runId, reason);
            deadline.ifPresent(d -> log.warn("Run {}/{} : arrêté à son échéance ({} s)", jobId, runId, d.maxDurationSeconds()));
            emit(tenantId, projectId, jobId, runId, "prestop", "Cleaning...", STOPPING, at, null);
            emit(tenantId, projectId, jobId, runId, "failed",
                    kerberos.map(KerberosRunFailures.Failure::eventMessage).or(() -> deadline.map(Deadline::eventMessage)).orElse("Oups..."),
                    "failed", at, endJournal(client, namespace, jobId, runId),
                    kerberos.map(KerberosRunFailures.Failure::code).orElse(deadline.isPresent() ? RunFailures.DEADLINE_EXCEEDED : null),
                    deadline.map(Deadline::metadata).orElse(null));
            this.stoppedJournals.remove(runId);
            archiveLogs(tenantId, jobId, runId);
            deleteRunConfigMaps(client, namespace, tenantId, jobId, runId);
            deleteKerberosCredentials(client, namespace, tenantId, jobId, runId);
            deleteRunCompanions(client, namespace, tenantId, jobId, runId);
            deleteSparkMembers(client, namespace, tenantId, jobId, runId);
        }
    }

    /**
     * Archive des journaux (absente quand le module de stockage des projets est coupé). {@code @Lazy} :
     * l'archive relit le journal par le scheduler, qui dépend de cet observateur.
     */
    private RunLogArchiveInputPort runLogArchive;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRunLogArchive(@Lazy RunLogArchiveInputPort runLogArchive) {
        this.runLogArchive = runLogArchive;
    }

    /**
     * Le journal du run est archivé AVANT la suppression des membres Spark et des compagnons Flink :
     * après, leur journal n'existe plus nulle part. Au mieux et borné : le ménage passe ensuite quoi
     * qu'il arrive.
     */
    void archiveLogs(String tenantId, String jobId, String runId) {
        if (this.runLogArchive == null) {
            return;
        }
        try {
            Tenant tenant = this.tenantRegistryAdapter.findTenantById(tenantId).block(Duration.ofSeconds(30));
            if (tenant == null) {
                return;
            }
            SystemAuthentications.runAsSystem(this.runLogArchive.archive(tenant, jobId, runId), tenantId, this.issuerOrigin)
                    .block(ARCHIVE_TIMEOUT);
        } catch (RuntimeException e) {
            log.warn("Run {}/{} : journal non archivé ({})", jobId, runId, e.getMessage());
        }
    }

    static final Duration ARCHIVE_TIMEOUT = Duration.ofSeconds(90);

    /**
     * Les ConfigMaps d'un run (run.sh, log4j, liquibase.properties…) n'ont pas d'ownerReference : le
     * Role n'accorde ni patch ni update sur les ConfigMaps, et elles doivent exister avant le pod.
     * {@code ttlSecondsAfterFinished} supprime le Job et ses pods, pas elles — elles restaient dans
     * graal-run pour toujours (dette 21, cinq orphelines mesurées). À la fin du Job (Completed,
     * Failed), après la lecture des résultats : supprimées par nom. Au mieux : un échec est journalisé.
     */
    private void deleteRunConfigMaps(KubernetesClient client, String namespace, String tenantId, String jobId, String runId) {
        if (!hasTenant(tenantId, jobId, runId, "ConfigMaps")) {
            return;
        }
        try {
            int deleted = KubernetesUtils.deleteEach(client.configMaps().inNamespace(namespace), runLabels(tenantId, jobId, runId));
            log.debug("Run {}/{} terminé : {} ConfigMap(s) supprimée(s)", jobId, runId, deleted);
        } catch (RuntimeException e) {
            log.warn("Run {}/{} terminé : ConfigMaps non supprimées ({})", jobId, runId, e.getMessage());
        }
    }

    /**
     * Revue sécurité de K2/K4 (2026-11-25, mineur 3) : le Secret du run ({@code <clé>-run-credentials}) qui porte une clé
     * Kerberos ({@code GRAAL_KRB5_PASSWORD} ou {@code GRAAL_KRB5_KEYTAB}) est SUPPRIMÉ à la fin du run, sans attendre que le
     * Job parte au bout de {@code ttlSecondsAfterFinished} (3 600 s) et l'emporte par {@code ownerReference}. Le Role n'a ni
     * {@code patch} ni {@code update} sur les Secrets : retirer les seules clés n'est pas possible, et plus rien n'en dépend
     * (le Job est fini, ses pods ne repartent pas ; les membres d'un run réparti partent avec lui). Lu PAR NOM (le Role n'a
     * pas {@code list}), supprimé seulement s'il porte le {@code tenant_id}, le {@code job_id} et le {@code run_id} du run
     * (comme les suppressions de #931). Au mieux : un échec est journalisé, le Job l'emporte encore au TTL.
     */
    static void deleteKerberosCredentials(KubernetesClient client, String namespace, String tenantId, String jobId, String runId) {
        if (!hasTenant(tenantId, jobId, runId, "Secret Kerberos du run")) {
            return;
        }
        String name = KubernetesJobSchedulerAdapter.runCredentialsSecretName(Utils.sig40(jobId, runId));
        try {
            io.fabric8.kubernetes.api.model.Secret secret = client.secrets().inNamespace(namespace).withName(name).get();
            if (secret == null || secret.getMetadata() == null) {
                return;
            }
            Map<String, String> labels = secret.getMetadata().getLabels();
            if (labels == null || !tenantId.equals(labels.get(KubernetesUtils.TENANT_ID)) || !jobId.equals(labels.get(KubernetesUtils.JOB_ID))
                    || !runId.equals(labels.get(KubernetesUtils.RUN_ID))) {
                log.warn("Run {}/{} terminé : Secret {} non supprimé (labels tenant_id, job_id, run_id absents ou d'un autre run)", jobId, runId, name);
                return;
            }
            Map<String, String> data = secret.getData();
            if (data == null || !(data.containsKey(KerberosConnections.PASSWORD_KEY) || data.containsKey(KerberosConnections.KEYTAB_KEY))) {
                return;
            }
            client.secrets().inNamespace(namespace).withName(name).delete();
            log.info("Run {}/{} terminé : Secret {} (clé Kerberos) supprimé sans attendre le TTL du Job", jobId, runId, name);
        } catch (RuntimeException e) {
            log.warn("Run {}/{} terminé : Secret Kerberos du run non supprimé ({})", jobId, runId, e.getMessage());
        }
    }

    /**
     * Les compagnons d'un run (lot L04, 2026-10-10) : le cluster Flink standalone (JobManager,
     * TaskManagers, Service, {@link RunFlinkCluster}). Possédés par le Job, ils partiraient avec lui —
     * mais le Job ne part qu'au bout de {@code ttlSecondsAfterFinished} (1 h) : sans ceci, des
     * TaskManagers inoccupés tiendraient leurs ressources une heure. Supprimés par nom à la fin du Job.
     * Un job docker continu (Deployment sans Job) n'a pas d'événement de Job : il n'est pas touché.
     */
    static void deleteRunCompanions(KubernetesClient client, String namespace, String tenantId, String jobId, String runId) {
        if (!hasTenant(tenantId, jobId, runId, "compagnons du run")) {
            return;
        }
        Map<String, String> labels = runLabels(tenantId, jobId, runId);
        try {
            int deployments = KubernetesUtils.deleteEach(client.apps().deployments().inNamespace(namespace), labels);
            int services = KubernetesUtils.deleteEach(client.services().inNamespace(namespace), labels);
            if (deployments + services > 0) {
                log.info("Run {}/{} terminé : {} Deployment(s) et {} Service(s) du run supprimé(s)", jobId, runId, deployments, services);
            }
        } catch (RuntimeException e) {
            log.warn("Run {}/{} terminé : compagnons du run non supprimés ({})", jobId, runId, e.getMessage());
        }
    }

    /**
     * Le sélecteur d'une suppression de fin de run (2026-11-25, durcissement après #928) : {@code tenant_id} en plus de
     * {@code job_id} et {@code run_id}. Sur une infrastructure globale, le namespace des runs est partagé entre locataires :
     * une suppression ne vise que les objets du locataire du run (label de confiance du pod, sinon {@code tenant_id} de
     * l'objet, ou locataire du run relu en base).
     */
    static Map<String, String> runLabels(String tenantId, String jobId, String runId, String... more) {
        Map<String, String> labels = new java.util.HashMap<>(Map.of(KubernetesUtils.TENANT_ID, tenantId,
                KubernetesUtils.JOB_ID, jobId, KubernetesUtils.RUN_ID, runId));
        for (int i = 0; i + 1 < more.length; i += 2) {
            labels.put(more[i], more[i + 1]);
        }
        return Map.copyOf(labels);
    }

    /** Sans locataire connu, rien n'est supprimé : un objet sans {@code tenant_id} n'est jamais visé (comme clean-tenant). */
    private static boolean hasTenant(String tenantId, String jobId, String runId, String what) {
        if (StringUtils.isBlank(tenantId)) {
            log.warn("Run {}/{} terminé : locataire inconnu, {} non supprimé(s) (le sélecteur exige tenant_id)", jobId, runId, what);
            return false;
        }
        return true;
    }

    /** Le label des membres d'un Spark distribué ({@code master}, {@code worker}, {@code service}). */
    static final String SPARK_MEMBER = "graal.systems/member";

    /**
     * À la fin du driver : le master et les workers (qui, eux, ne finissent jamais seuls) et le Service du
     * run sont supprimés PAR NOM (le Role n'a pas {@code deletecollection}). Au mieux, comme les ConfigMaps.
     */
    static void deleteSparkMembers(KubernetesClient client, String namespace, String tenantId, String jobId, String runId) {
        if (!hasTenant(tenantId, jobId, runId, "membres Spark")) {
            return;
        }
        try {
            int deleted = 0;
            for (String member : List.of("master", "worker")) {
                deleted += KubernetesUtils.deleteEach(client.batch().v1().jobs().inNamespace(namespace),
                        runLabels(tenantId, jobId, runId, SPARK_MEMBER, member));
            }
            deleted += KubernetesUtils.deleteEach(client.services().inNamespace(namespace),
                    runLabels(tenantId, jobId, runId, SPARK_MEMBER, "service"));
            if (deleted > 0) {
                log.info("Run {}/{} terminé : {} membre(s) Spark supprimé(s)", jobId, runId, deleted);
            }
        } catch (RuntimeException e) {
            log.warn("Run {}/{} terminé : membres Spark non supprimés ({})", jobId, runId, e.getMessage());
        }
    }

    /** Le label des membres d'un run kerbérisé retenus jusqu'au démarrage du driver (gabarits Spark réparti et Flink). */
    static final String KERBEROS_GATE = "graal.systems/kerberos-gate";
    /** Le nombre de répliques d'un Deployment retenu (posé par le gabarit, qui le crée à 0). */
    static final String GATED_REPLICAS = "graal.systems/replicas";

    /**
     * ADR 0114, lot K1, seconde partie (revue sécurité du 2026-11-23, n° 1) : les membres d'un run kerbérisé (workers de
     * Spark réparti, JobManager et TaskManagers de Flink) naissent retenus — Job suspendu, Deployment à 0 réplique — et
     * partent quand le conteneur du driver démarre, donc après SON kinit réussi. Une keytab au mauvais kvno ne coûte ainsi
     * qu'une demande au KDC : un Active Directory compte chaque « Preauthentication failed » pour verrouiller le compte de
     * service du client, partagé peut-être avec sa production. Idempotent (un Job déjà repris, un Deployment déjà à sa
     * taille ne bougent pas) ; une erreur est journalisée — sans membres, le driver échoue de lui-même à son délai.
     */
    static void releaseKerberosGate(KubernetesClient client, String namespace, String tenantId, String jobId, String runId) {
        // tenant_id en plus de job_id et run_id (2026-11-25, comme les suppressions de #931) : le namespace des runs d'une
        // infrastructure globale est partagé entre locataires, un patch ne vise que les objets du locataire du run.
        if (StringUtils.isBlank(tenantId)) {
            log.warn("Run {}/{} : locataire inconnu, membres kerbérisés non repris (le sélecteur exige tenant_id)", jobId, runId);
            return;
        }
        Map<String, String> labels = runLabels(tenantId, jobId, runId, KERBEROS_GATE, "driver");
        try {
            int released = 0;
            for (io.fabric8.kubernetes.api.model.batch.v1.Job member : client.batch().v1().jobs().inNamespace(namespace)
                    .withLabels(labels).list().getItems()) {
                if (member.getSpec() != null && Boolean.TRUE.equals(member.getSpec().getSuspend())) {
                    client.batch().v1().jobs().inNamespace(namespace).withName(member.getMetadata().getName())
                            .patch(io.fabric8.kubernetes.client.dsl.base.PatchContext.of(io.fabric8.kubernetes.client.dsl.base.PatchType.JSON_MERGE),
                                    "{\"spec\":{\"suspend\":false}}");
                    released++;
                }
            }
            for (io.fabric8.kubernetes.api.model.apps.Deployment member : client.apps().deployments().inNamespace(namespace)
                    .withLabels(labels).list().getItems()) {
                Map<String, String> annotations = member.getMetadata().getAnnotations();
                String wanted = annotations == null ? null : annotations.get(GATED_REPLICAS);
                if (wanted == null || !wanted.matches("[1-9][0-9]{0,2}") || member.getSpec() == null
                        || member.getSpec().getReplicas() == null || member.getSpec().getReplicas() != 0) {
                    continue;
                }
                client.apps().deployments().inNamespace(namespace).withName(member.getMetadata().getName())
                        .patch(io.fabric8.kubernetes.client.dsl.base.PatchContext.of(io.fabric8.kubernetes.client.dsl.base.PatchType.JSON_MERGE),
                                "{\"spec\":{\"replicas\":" + Integer.parseInt(wanted) + "}}");
                released++;
            }
            if (released > 0) {
                log.info("Run {}/{} : driver démarré (ticket Kerberos obtenu), {} membre(s) du run repris", jobId, runId, released);
            }
        } catch (RuntimeException e) {
            log.warn("Run {}/{} : membres kerbérisés non repris ({})", jobId, runId, e.getMessage());
        }
    }

    /** Vrai si le conteneur {@code <clé>-driver} d'un pod principal du run a démarré (il tourne, ou a fini). */
    static boolean driverStarted(KubernetesClient client, String namespace, String runId) {
        try {
            return client.pods().inNamespace(namespace).withLabel(KubernetesUtils.RUN_ID, runId)
                    .withLabel(KubernetesUtils.POD_TYPE, "main").list().getItems().stream()
                    .filter(p -> p.getStatus() != null && p.getStatus().getContainerStatuses() != null)
                    .flatMap(p -> p.getStatus().getContainerStatuses().stream())
                    .anyMatch(s -> s.getName() != null && s.getName().endsWith("-driver") && s.getState() != null
                            && (s.getState().getRunning() != null || s.getState().getTerminated() != null));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Le label des pods du cluster Flink d'un run (JobManager, TaskManagers : des Deployments). */
    static final String FLINK_ROLE = "flink_role";

    /**
     * Contre-revue sécurité du 2026-11-23, n° 2 : un pod de Deployment (JobManager, TaskManager de Flink) recréé pendant
     * le run (OOM, éviction, drain) refait son {@code kinit} ; une keytab devenue fausse entre-temps le ferait boucler en
     * CrashLoopBackOff, une demande en échec au KDC par relance, jusqu'à la fin du run — un AD verrouille le compte de
     * service du client. Au premier « BackOff » d'un tel pod dont le {@code kinit} est sorti sur une panne DÉFINITIVE
     * (tout sauf un KDC injoignable) : les Deployments du run passent à 0 réplique, le run échoue avec la raison nommée et
     * son driver est arrêté (les membres, qu'il possède, partent avec lui).
     */
    void stopKerberosMemberLoop(KubernetesClient client, String namespace, Pod pod, String tenantId, String projectId,
                                String jobId, String runId, Instant at) {
        Optional<KerberosRunFailures.Failure> failure = definitiveKinitFailure(pod);
        if (failure.isEmpty()) {
            return;
        }
        log.warn("Run {}/{} : {} du pod {} en échec définitif ({}) : cluster Flink arrêté, le run échoue", jobId, runId,
                KerberosRunFailures.KINIT, pod.getMetadata().getName(), failure.get().code());
        stopFlinkCluster(client, namespace, tenantId, jobId, runId);
        emit(tenantId, projectId, jobId, runId, "prestop", "Cleaning...", STOPPING, at, null);
        emit(tenantId, projectId, jobId, runId, "failed", "Flink " + pod.getMetadata().getLabels().get(FLINK_ROLE) + " failed: "
                + failure.get().eventMessage(), "failed", at, null, failure.get().code());
        stopDriver(client, namespace, tenantId, jobId, runId);
    }

    /** L'échec du {@code kinit} d'un pod qui ne se corrige pas en relançant (tout sauf un KDC injoignable), sinon vide. */
    static Optional<KerberosRunFailures.Failure> definitiveKinitFailure(Pod pod) {
        return KerberosRunFailures.of(List.of(pod))
                .filter(f -> (KerberosRunFailures.KINIT.equals(f.container()) || KerberosRunFailures.TOKENS.equals(f.container()))
                        && !"KERBEROS_KDC_UNREACHABLE".equals(f.code()));
    }

    /** Les Deployments du run (JobManager, TaskManagers) à 0 réplique : plus aucun pod, plus aucun kinit. Au mieux. */
    static void stopFlinkCluster(KubernetesClient client, String namespace, String tenantId, String jobId, String runId) {
        // tenant_id dans le sélecteur (2026-11-25, comme releaseKerberosGate) : jamais le Deployment d'un autre locataire.
        if (StringUtils.isBlank(tenantId)) {
            log.warn("Run {}/{} : locataire inconnu, cluster Flink non arrêté (le sélecteur exige tenant_id)", jobId, runId);
            return;
        }
        try {
            for (io.fabric8.kubernetes.api.model.apps.Deployment member : client.apps().deployments().inNamespace(namespace)
                    .withLabels(runLabels(tenantId, jobId, runId)).list().getItems()) {
                client.apps().deployments().inNamespace(namespace).withName(member.getMetadata().getName())
                        .patch(io.fabric8.kubernetes.client.dsl.base.PatchContext.of(io.fabric8.kubernetes.client.dsl.base.PatchType.JSON_MERGE),
                                "{\"spec\":{\"replicas\":0}}");
            }
        } catch (RuntimeException e) {
            log.warn("Run {}/{} : cluster Flink non arrêté ({})", jobId, runId, e.getMessage());
        }
    }

    /** Un membre a échoué : le Job du driver est supprimé ; les membres, qu'il possède, partent avec lui. */
    private void stopDriver(KubernetesClient client, String namespace, String tenantId, String jobId, String runId) {
        try {
            client.batch().v1().jobs().inNamespace(namespace).withName(Utils.sig40(jobId, runId) + "-job").delete();
        } catch (RuntimeException e) {
            log.warn("Run {}/{} : driver non arrêté ({})", jobId, runId, e.getMessage());
        }
        deleteSparkMembers(client, namespace, tenantId, jobId, runId);
    }

    private void processPod(KubernetesClient client, String namespace, Pod pod, String reason, String message, Instant at) {
        Map<String, String> labels = pod.getMetadata().getLabels();
        String tenantId = KubernetesUtils.tenantOf(labels);
        String projectId = KubernetesUtils.projectOf(labels);
        String jobId = labels.get(KubernetesUtils.JOB_ID);
        String runId = labels.get(KubernetesUtils.RUN_ID);
        if (StringUtils.isNotBlank(jobId) && StringUtils.isNotBlank(runId) && labels.containsKey(FLINK_ROLE)
                && "BackOff".equalsIgnoreCase(reason)) {
            stopKerberosMemberLoop(client, namespace, pod, tenantId, projectId, jobId, runId, at);
            return;
        }
        if (StringUtils.isBlank(jobId) || StringUtils.isBlank(runId)
                || !"main".equalsIgnoreCase(labels.get(KubernetesUtils.POD_TYPE))) {
            return;
        }
        String key = Utils.sig40(jobId, runId);
        if ("Killing".equalsIgnoreCase(reason) && ("Stopping container " + key + "-driver").equalsIgnoreCase(message)) {
            // #1048 : le conteneur principal est ARRÊTÉ (échéance du Job, éviction, suppression) : son journal est lu tant
            // que le pod existe encore — à la fin du Job, Kubernetes l'aura déjà supprimé, et le journal avec lui.
            keepStoppedJournal(client, namespace, jobId, runId);
        } else if ("Started".equalsIgnoreCase(reason) && ("Started container " + key + "-driver").equalsIgnoreCase(message)) {
            emit(tenantId, projectId, jobId, runId, "started", "Run just started!", "running", at, null);
            // Le conteneur du driver ne démarre qu'après SON kinit réussi : les membres d'un run kerbérisé partent maintenant.
            releaseKerberosGate(client, namespace, tenantId, jobId, runId);
        } else if (("Failed".equalsIgnoreCase(reason) || "BackOff".equalsIgnoreCase(reason)) && isPullFailure(pod)) {
            // Lot L1 (ADR 0083) : <clé>-pull est créé APRÈS le Job ; le premier pull peut échouer avant lui.
            // Kubernetes relance le pull (back-off) : tant que le pod est jeune, ce n'est pas un échec du run.
            if (!pullGraceElapsed(pod, at, this.imagePullGrace)) {
                log.info("Run {}/{} : pull d'image en échec, transitoire (le Secret {} vient d'être posé), Kubernetes réessaie", jobId, runId, RegistryPullSecret.name(key));
                return;
            }
            log.warn("Run {}/{} : l'image n'est toujours pas tirée après {} : le run échoue", jobId, runId, this.imagePullGrace);
            emit(tenantId, projectId, jobId, runId, "prestop", "Cleaning...", STOPPING, at, null);
            emit(tenantId, projectId, jobId, runId, "failed", "Image pull failed: " + StringUtils.abbreviate(message, 300), "failed", at, null);
            stopDriver(client, namespace, tenantId, jobId, runId);
            deleteRunConfigMaps(client, namespace, tenantId, jobId, runId);
            deleteKerberosCredentials(client, namespace, tenantId, jobId, runId);
            deleteRunCompanions(client, namespace, tenantId, jobId, runId);
        }
    }

    /** Un conteneur du pod attend sur {@code ErrImagePull} ou {@code ImagePullBackOff}. */
    static boolean isPullFailure(Pod pod) {
        if (pod.getStatus() == null) {
            return false;
        }
        java.util.stream.Stream<io.fabric8.kubernetes.api.model.ContainerStatus> all = java.util.stream.Stream.concat(
                pod.getStatus().getContainerStatuses().stream(), pod.getStatus().getInitContainerStatuses().stream());
        return all.anyMatch(cs -> cs.getState() != null && cs.getState().getWaiting() != null
                && ("ErrImagePull".equals(cs.getState().getWaiting().getReason())
                || "ImagePullBackOff".equals(cs.getState().getWaiting().getReason())));
    }

    /** Vrai quand le pod existe depuis plus que {@code grace} à l'instant {@code at} : le pull n'est plus transitoire. */
    static boolean pullGraceElapsed(Pod pod, Instant at, Duration grace) {
        String created = pod.getMetadata() == null ? null : pod.getMetadata().getCreationTimestamp();
        if (created == null) {
            return false;
        }
        Instant since = OffsetDateTime.parse(created, DateTimeFormatter.ISO_DATE_TIME).toInstant();
        return !at.isBefore(since.plus(grace));
    }

    /**
     * #1048 : un Job arrêté à son échéance ({@code activeDeadlineSeconds}) — la durée maximale qui s'appliquait, lue dans
     * sa spécification ({@code null} si illisible). C'est le {@code timeout_seconds} du job, ou, plus court, le
     * {@code max_run_duration_seconds} de la politique de l'agent qui a lancé le run.
     */
    record Deadline(Long maxDurationSeconds) {
        String eventMessage() {
            return RunFailures.deadlineMessage(this.maxDurationSeconds);
        }

        Map<String, Object> metadata() {
            return this.maxDurationSeconds == null ? null : Map.of(RunFailures.MAX_DURATION_SECONDS, this.maxDurationSeconds);
        }
    }

    /** La raison d'événement d'un Job arrêté à son échéance. */
    static final String DEADLINE_EXCEEDED = "DeadlineExceeded";

    /**
     * #1048 : le run a-t-il échoué parce que son Job a atteint son échéance ? Oui si l'événement le dit
     * ({@code DeadlineExceeded}) ou si la condition {@code Failed} du Job principal porte cette raison (fin reprise par
     * {@link #reconcile}, ou membre Spark). La durée vient du Job principal ; illisible : la raison seule. Visible pour les tests.
     */
    Optional<Deadline> deadlineExceeded(KubernetesClient client, String namespace, String jobId, String runId, String reason) {
        boolean byEvent = DEADLINE_EXCEEDED.equalsIgnoreCase(reason);
        try {
            List<Job> jobs = client.batch().v1().jobs().inNamespace(namespace)
                    .withLabels(Map.of(KubernetesUtils.JOB_ID, jobId, KubernetesUtils.RUN_ID, runId))
                    .list().getItems();
            Job main = (jobs == null ? List.<Job>of() : jobs).stream()
                    .filter(j -> j.getMetadata() != null && (j.getMetadata().getLabels() == null
                            || (!j.getMetadata().getLabels().containsKey(SPARK_MEMBER) && !j.getMetadata().getLabels().containsKey(YARN_SLOT))))
                    .findFirst().orElse(null);
            if (main == null) {
                return byEvent ? Optional.of(new Deadline(null)) : Optional.empty();
            }
            boolean byCondition = main.getStatus() != null && main.getStatus().getConditions() != null
                    && main.getStatus().getConditions().stream().anyMatch(c -> ("Failed".equals(c.getType()) || "FailureTarget".equals(c.getType()))
                    && "True".equalsIgnoreCase(c.getStatus()) && DEADLINE_EXCEEDED.equals(c.getReason()));
            if (!byEvent && !byCondition) {
                return Optional.empty();
            }
            return Optional.of(new Deadline(main.getSpec() == null ? null : main.getSpec().getActiveDeadlineSeconds()));
        } catch (RuntimeException e) {
            log.debug("Run {}/{} : Job illisible pour son échéance ({})", jobId, runId, e.getMessage());
            return byEvent ? Optional.of(new Deadline(null)) : Optional.empty();
        }
    }

    /** #1048 : le journal lu à l'arrêt du conteneur principal, et quand. */
    record StoppedJournal(RunJournal journal, Instant at) {
    }

    /**
     * #1048 : les journaux lus à l'arrêt du conteneur principal ({@code Killing}), par run, repris par {@link #endJournal}
     * quand le Job finit SANS plus aucun pod (échéance dépassée : le contrôleur des Jobs supprime les pods, puis pose
     * {@code Failed} et émet {@code DeadlineExceeded} une fois qu'ils sont partis). En mémoire du leader seul (c'est lui qui
     * voit les deux événements) ; bornés en nombre ({@link #STOPPED_JOURNALS_MAX}) et en âge ({@link #STOPPED_JOURNALS_TTL}) :
     * un run tué par l'API n'émet plus d'événement de fin, son entrée part à l'échéance.
     */
    final Map<String, StoppedJournal> stoppedJournals = new ConcurrentHashMap<>();

    static final int STOPPED_JOURNALS_MAX = 256;
    static final Duration STOPPED_JOURNALS_TTL = Duration.ofMinutes(30);

    /** Lit et garde le journal d'un conteneur principal qu'on arrête. Au mieux : illisible, rien n'est gardé. Visible pour les tests. */
    void keepStoppedJournal(KubernetesClient client, String namespace, String jobId, String runId) {
        Instant now = Instant.now();
        this.stoppedJournals.values().removeIf(k -> k.at().isBefore(now.minus(STOPPED_JOURNALS_TTL)));
        if (this.stoppedJournals.size() >= STOPPED_JOURNALS_MAX && !this.stoppedJournals.containsKey(runId)) {
            this.stoppedJournals.entrySet().stream()
                    .min(java.util.Comparator.comparing(e -> e.getValue().at()))
                    .ifPresent(oldest -> this.stoppedJournals.remove(oldest.getKey()));
        }
        RunJournal journal = journal(client, namespace, jobId, runId);
        if (journal == null) {
            log.info("Run {}/{} : conteneur principal arrêté, journal illisible", jobId, runId);
            return;
        }
        this.stoppedJournals.put(runId, new StoppedJournal(journal, now));
        log.info("Run {}/{} : conteneur principal arrêté, journal lu avant la suppression du pod", jobId, runId);
    }

    /**
     * Les résultats que le run a publiés dans son journal ({@link RunResults}) : la fin du journal du
     * conteneur principal ({@code <clé>-driver}) de son DERNIER pod. Jamais bloquant pour l'événement :
     * un journal illisible (pod déjà collecté, nœud perdu) rend {@code null}, et l'état du run passe.
     */
    Map<String, Object> results(KubernetesClient client, String namespace, String jobId, String runId) {
        RunJournal journal = journal(client, namespace, jobId, runId);
        return journal == null ? null : journal.results();
    }

    /** L'état des conteneurs principaux d'un run, pour {@link #endJournal}. */
    enum DriverState { RUNNING, DONE, UNREADABLE }

    /**
     * Le journal lu à la FIN d'un run, AVANT l'événement qui pose le statut terminal (2026-11-26) : cet événement porte
     * les résultats, et rien ne les écrit plus après lui. Lu tout de suite ; sans résultats, relu seulement si le conteneur
     * principal tourne encore (le Job est fini mais le pod s'arrête : délai du Job dépassé) ou si l'état ou le journal
     * n'ont pas pu être lus — et jamais au-delà de {@link #resultsWait}. Un conteneur terminé sans ligne
     * {@code GRAAL_RUN_RESULTS} ne retarde pas la fin : il n'en publiera plus. Visible pour les tests.
     */
    RunJournal endJournal(KubernetesClient client, String namespace, String jobId, String runId) {
        RunJournal journal = liveEndJournal(client, namespace, jobId, runId);
        if (journal != null) {
            return journal;
        }
        // #1048 : plus aucun pod (Job arrêté à son échéance : Kubernetes supprime ses pods AVANT de le dire fini) — le
        // journal lu quand le conteneur principal a été arrêté, s'il y en a un.
        StoppedJournal kept = this.stoppedJournals.remove(runId);
        if (kept != null) {
            log.info("Run {}/{} : plus de pod à la fin du Job, journal lu à l'arrêt du conteneur principal ({}) repris", jobId, runId, kept.at());
            return kept.journal();
        }
        return null;
    }

    /** Le journal lu au pod à la fin du run ({@link #endJournal}), sans repli. */
    private RunJournal liveEndJournal(KubernetesClient client, String namespace, String jobId, String runId) {
        long deadline = System.nanoTime() + this.resultsWait.toNanos();
        RunJournal journal = journal(client, namespace, jobId, runId);
        if (hasResults(journal)) {
            return journal;
        }
        DriverState state = driverState(client, namespace, jobId, runId);
        while (!hasResults(journal) && (state == DriverState.RUNNING || state == DriverState.UNREADABLE
                || (state == DriverState.DONE && journal == null && hasMainPod(client, namespace, runId)))) {
            if (System.nanoTime() + this.resultsPoll.toNanos() > deadline) {
                // Dernière lecture : un conteneur encore en marche a pu publier depuis la première.
                RunJournal last = state == DriverState.RUNNING ? journal(client, namespace, jobId, runId) : null;
                journal = last != null ? last : journal;
                if (!hasResults(journal)) {
                    log.info("Run {}/{} : aucun résultat lu dans le journal en {} (conteneur principal {}) : le run finit sans résultats",
                            jobId, runId, this.resultsWait, state);
                }
                return journal;
            }
            try {
                Thread.sleep(this.resultsPoll.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return journal;
            }
            state = driverState(client, namespace, jobId, runId);
            if (state != DriverState.RUNNING) {
                RunJournal again = journal(client, namespace, jobId, runId);
                journal = again != null ? again : journal;
            }
        }
        return journal;
    }

    private static boolean hasResults(RunJournal journal) {
        return journal != null && journal.results() != null;
    }

    /** Un conteneur {@code <clé>-driver} d'un pod principal du run tourne-t-il encore ? Visible pour les tests. */
    DriverState driverState(KubernetesClient client, String namespace, String jobId, String runId) {
        String driver = Utils.sig40(jobId, runId) + "-driver";
        try {
            List<Pod> pods = client.pods().inNamespace(namespace)
                    .withLabel(KubernetesUtils.RUN_ID, runId)
                    .withLabel(KubernetesUtils.POD_TYPE, "main")
                    .list().getItems();
            for (Pod pod : pods == null ? List.<Pod>of() : pods) {
                if (pod.getStatus() == null || pod.getStatus().getContainerStatuses() == null) {
                    continue;
                }
                boolean running = pod.getStatus().getContainerStatuses().stream()
                        .anyMatch(c -> driver.equals(c.getName()) && c.getState() != null && c.getState().getRunning() != null);
                if (running) {
                    return DriverState.RUNNING;
                }
            }
            return DriverState.DONE;
        } catch (RuntimeException e) {
            log.debug("Run {} : état du conteneur principal illisible ({})", runId, e.getMessage());
            return DriverState.UNREADABLE;
        }
    }

    /** Le run a-t-il encore un pod principal (sinon son journal n'existe plus : rien à attendre) ? */
    private static boolean hasMainPod(KubernetesClient client, String namespace, String runId) {
        try {
            List<Pod> pods = client.pods().inNamespace(namespace)
                    .withLabel(KubernetesUtils.RUN_ID, runId)
                    .withLabel(KubernetesUtils.POD_TYPE, "main")
                    .list().getItems();
            return pods != null && !pods.isEmpty();
        } catch (RuntimeException e) {
            return true;
        }
    }

    /**
     * Ce que le run a publié dans son journal : ses résultats et, depuis le lot L07, ses artefacts ; depuis
     * les lots L3 et L4 (ADR 0083 §4), la fin du journal à conserver ({@code log}) et le rapport d'exécution ({@code report}).
     */
    record RunJournal(Map<String, Object> results, Map<String, Object> artifacts, String log, Map<String, Object> report) {
        RunJournal(Map<String, Object> results, Map<String, Object> artifacts) {
            this(results, artifacts, null, null);
        }
    }

    /**
     * Lignes de fin de journal relues pour la CONSERVATION (lot L3) : assez pour dépasser 1 Mio sur des
     * lignes ordinaires ; {@code RunRetentionManager} coupe ensuite à l'octet près.
     */
    static final int RETAINED_LINES = 20000;

    /**
     * La fin du journal du conteneur principal, lue UNE fois ({@link RunArtifacts#TAIL_LINES} lignes) :
     * résultats ({@link RunResults}) et artefacts ({@link RunArtifacts} : lignage OpenLineage, rapport
     * qualité, aperçu). Jamais bloquant pour l'événement : illisible → {@code null}.
     */
    RunJournal journal(KubernetesClient client, String namespace, String jobId, String runId) {
        try {
            List<Pod> pods = client.pods().inNamespace(namespace)
                    .withLabel(KubernetesUtils.RUN_ID, runId)
                    .withLabel(KubernetesUtils.POD_TYPE, "main")
                    .list().getItems();
            // Les candidats dans l'ordre de resultCandidates (ADR 0048 : un entraînement distribué publie
            // depuis un pod précis) ; chaque journal est lu UNE fois, assez long pour les artefacts (lot L07).
            RunJournal first = null;
            List<Pod> candidates = resultCandidates(pods);
            // Lot L3 : la fin du journal du pod principal, lue une fois avec horodatage, pour la conserver en base.
            String retained = candidates.isEmpty() ? null : retainedLog(client, namespace, candidates.get(0), jobId, runId);
            for (Pod pod : candidates) {
                try {
                    String log = client.pods().inNamespace(namespace).withName(pod.getMetadata().getName())
                            .inContainer(Utils.sig40(jobId, runId) + "-driver")
                            .tailingLines(Math.max(RunResults.TAIL_LINES, RunArtifacts.TAIL_LINES))
                            .getLog();
                    Optional<Map<String, Object>> parsed = RunResults.parse(log);
                    RunJournal journal = new RunJournal(parsed.orElse(null), RunArtifacts.parse(log), retained,
                            RunReports.parse(log).orElse(null));
                    if (parsed.isPresent()) {
                        return journal;
                    }
                    if (first == null) {
                        first = journal;
                    }
                } catch (Exception e) {
                    log.debug("Journal du pod {} illisible : {}", pod.getMetadata().getName(), e.getMessage());
                }
            }
            // Aucun résultat publié : les artefacts du premier candidat (le dernier pod d'un run mono-pod).
            return first;
        } catch (Exception e) {
            log.warn("Résultats du run {}/{} illisibles dans le journal : {}", jobId, runId, e.getMessage());
            return null;
        }
    }

    /** La fin du journal horodaté du conteneur principal d'un pod, sans la ligne du rapport ; {@code null} si illisible. */
    private String retainedLog(KubernetesClient client, String namespace, Pod pod, String jobId, String runId) {
        try {
            return RunArtifacts.stripLineage(RunReports.strip(client.pods().inNamespace(namespace).withName(pod.getMetadata().getName())
                    .inContainer(Utils.sig40(jobId, runId) + "-driver")
                    .usingTimestamps()
                    .tailingLines(RETAINED_LINES)
                    .getLog()));
        } catch (Exception e) {
            log.debug("Journal à conserver du pod {} illisible : {}", pod.getMetadata().getName(), e.getMessage());
            return null;
        }
    }

    /**
     * Les pods dont on lit les résultats, dans l'ordre : un run mono-pod, son DERNIER pod (une
     * relance l'emporte) ; un entraînement distribué (ADR 0048), ses pods par index croissant —
     * le coordinateur d'abord, puis le premier qui en publie (MXNet : le scheduler, index 0, ne
     * publie rien ; c'est le worker de rang 0, index 2, qui le fait). Visible pour les tests.
     */
    static List<Pod> resultCandidates(List<Pod> pods) {
        List<Pod> dated = pods.stream()
                .filter(p -> p.getMetadata() != null && p.getMetadata().getCreationTimestamp() != null)
                .toList();
        if (dated.stream().anyMatch(p -> completionIndex(p) != null)) {
            return dated.stream()
                    .filter(p -> completionIndex(p) != null)
                    .sorted(java.util.Comparator.comparingInt((Pod p) -> parseIndex(completionIndex(p)))
                            .thenComparing(p -> p.getMetadata().getCreationTimestamp(), java.util.Comparator.reverseOrder()))
                    .toList();
        }
        return dated.stream()
                .max(java.util.Comparator.comparing(p -> p.getMetadata().getCreationTimestamp()))
                .map(List::of).orElse(List.of());
    }

    private static int parseIndex(String index) {
        try {
            return Integer.parseInt(index);
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }

    /** L'index d'un pod de Job indexé ({@code batch.kubernetes.io/job-completion-index}), ou {@code null}. */
    static String completionIndex(Pod pod) {
        Map<String, String> annotations = pod.getMetadata() == null ? null : pod.getMetadata().getAnnotations();
        return annotations == null ? null : annotations.get("batch.kubernetes.io/job-completion-index");
    }

    /**
     * La panne Kerberos nommée des pods du run ({@link KerberosRunFailures}), lue dans l'état des init-containers ;
     * rien si le cluster ne répond pas : l'échec reste « Oups... », jamais un événement perdu.
     */
    Optional<KerberosRunFailures.Failure> kerberosFailure(KubernetesClient client, String namespace, String runId) {
        try {
            // TOUS les pods du run (lot K1, seconde partie, 2026-11-23) : le driver, mais aussi le master et les workers de
            // Spark réparti, le JobManager et les TaskManagers de Flink — chacun a sa paire kinit + krb5-renew.
            return KerberosRunFailures.of(client.pods().inNamespace(namespace)
                    .withLabel(KubernetesUtils.RUN_ID, runId)
                    .list().getItems());
        } catch (RuntimeException e) {
            log.debug("Run {} : état des init-containers illisible ({})", runId, e.getMessage());
            return Optional.empty();
        }
    }

    /** Remet l'événement au manager, en mémoire, sous l'authentification système du locataire. */
    void emit(String tenantId, String projectId, String jobId, String runId,
                      String type, String message, String status, Instant at, RunJournal journal) {
        emit(tenantId, projectId, jobId, runId, type, message, status, at, journal, null);
    }

    /** {@code reason} : la raison nommée d'un échec (métadonnée {@code reason} de l'événement), ou {@code null}. */
    void emit(String tenantId, String projectId, String jobId, String runId,
                      String type, String message, String status, Instant at, RunJournal journal, String reason) {
        emit(tenantId, projectId, jobId, runId, type, message, status, at, journal, reason, null);
    }

    /** {@code detail} : ce qui précise la raison (#1048 : {@code max_duration_seconds}), dans les métadonnées de l'événement. */
    void emit(String tenantId, String projectId, String jobId, String runId,
                      String type, String message, String status, Instant at, RunJournal journal, String reason,
                      Map<String, Object> detail) {
        Map<String, Object> results = journal == null ? null : journal.results();
        Map<String, Object> artifacts = journal == null ? null : journal.artifacts();
        try {
            Tenant tenant = this.tenantRegistryAdapter.findTenantById(tenantId).block(Duration.ofSeconds(30));
            if (tenant == null) {
                log.warn("Locataire {} inconnu pour le run {}/{} : événement {} ignoré", tenantId, jobId, runId, type);
                countEvent("error");
                return;
            }
            graal.systems.system.Event event = new graal.systems.system.Event();
            event.setTenantId(tenantId);
            event.setObjectType("run");
            event.setObjectId(runId);
            event.setType(type);
            event.setMessage(message);
            event.setAt(at);
            Metadata metadata = new Metadata();
            metadata.set(KubernetesUtils.PROJECT_ID, projectId);
            metadata.set(KubernetesUtils.JOB_ID, jobId);
            metadata.set("status", status);
            if (reason != null) {
                metadata.set(RunFailures.REASON, reason);
                if (detail != null) {
                    detail.forEach((k, v) -> {
                        if (v != null) {
                            metadata.set(k, v);
                        }
                    });
                }
            }
            if (results != null) {
                metadata.set(RESULTS, results);
            }
            if (artifacts != null && !artifacts.isEmpty()) {
                metadata.set(graal.systems.system.port.LineageManagerInputPort.ARTIFACTS, artifacts);
            }
            if (journal != null && StringUtils.isNotEmpty(journal.log())) {
                metadata.set(RunRetentionManagerInputPort.LOG, journal.log());
            }
            if (journal != null && journal.report() != null && !journal.report().isEmpty()) {
                metadata.set(RunRetentionManagerInputPort.REPORT, journal.report());
            }
            event.setMetadata(metadata);

            graal.systems.system.Event created = SystemAuthentications
                    .runAsSystem(this.eventManagerInputPort.createEventForObjectTypeAndId(tenant, event), tenantId, this.issuerOrigin)
                    .block(Duration.ofSeconds(60));
            if (created == null) {
                log.debug("Événement {} déjà traité pour le run {}/{}", type, jobId, runId);
                countEvent("duplicate");
            } else {
                log.info("Run {}/{} : {} → statut {}", jobId, runId, type, status);
                countEvent("applied");
            }
        } catch (Exception e) {
            log.error("Événement {} du run {}/{} non enregistré", type, jobId, runId, e);
            countEvent("error");
        }
    }
}

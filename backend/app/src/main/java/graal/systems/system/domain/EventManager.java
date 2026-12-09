package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.*;
import graal.systems.system.adapter.*;
import graal.systems.system.port.EventManagerInputPort;
import graal.systems.system.port.NotificationManagerInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.core.*;
import graal.systems.core.date.InstantFactory;
import graal.systems.core.metrics.GraalObservations;
import io.micrometer.common.KeyValues;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class EventManager implements EventManagerInputPort {

    public static final String COMPLETE = "complete";
    public static final String FAILED = "failed";
    public static final String STARTED = "started";
    public static final String PROJECT_ID = "project_id";
    public static final String JOB_ID = "job_id";
    public static final String RUN_ID = "run_id";

    private final InstantFactory instantFactory;
    private final EventRepositoryAdapter eventRepositoryAdapter;
    private final JobRepositoryAdapter jobRepositoryAdapter;
    private final WorkflowRepositoryAdapter workflowRepositoryAdapter;
    private final NotificationManagerInputPort notificationManagerInputPort;
    private final UsageRepositoryAdapter usageRepositoryAdapter;
    private final NotificationRepositoryAdapter notificationRepositoryAdapter;
    private final RbacService rbacService;
    /** Lot L5 (2026-10-21) : durée des runs terminés. Absent si {@code graal.metrics.runs.enabled=false} (ou en test). */
    @Autowired(required = false)
    private RunSlaMetrics slaMetrics;
    /** Lot L07 : lignage, qualité et catalogue en fin de run (artefacts relus dans le journal). */
    private final graal.systems.system.port.LineageManagerInputPort lineageManagerInputPort;
    /** Lot L07 (F2.4) : la fin d'un run d'aperçu. */
    private final graal.systems.system.port.LowCodePreviewManagerInputPort lowCodePreviewManagerInputPort;
    /** Lots L3 et L4 : fin du journal et rapport d'exécution conservés en base à la fin du run. */
    private final graal.systems.system.port.RunRetentionManagerInputPort runRetentionManagerInputPort;

    public static long computeUsageForDuration(Duration duration) {
        return (long) Math.ceil(Math.abs(((double) duration.toSeconds()) / 60));
    }

    public static Map<String, Integer> getInstanceTypes(Job job) {
        if (job.getOptions() instanceof SqlOptions) {
            // F3.3 (lot L05) : un job SQL tourne dans graal-api et dans le moteur, aucun pod à facturer.
            return new HashMap<>();
        }
        if (DistributedTraining.isDistributed(job.getOptions())) {
            return distributedInstanceTypes(job.getOptions());
        }
        Map<String, Integer> list = new HashMap<>();
        list.put(job.getOptions().getInstanceType(), 1);

        // S0 : switch à patrons (avant-première JDK 17) réécrit en instanceof, même ordre de test.
        Object jobOptions = job.getOptions();
        if (jobOptions instanceof DaskOptions) {
            // Dask LOCAL (D1, v1.1) : un seul pod, celui d'instanceType, déjà compté plus haut.
        } else if (jobOptions instanceof FlinkOptions || jobOptions instanceof BeamOptions) {
            // Flink LOCAL (ADR 0044) : un seul pod, celui d'instanceType, déjà compté plus haut. En cluster
            // STANDALONE (et Beam sur FlinkRunner) : + le JobManager et les TaskManagers du run.
            try {
                FlinkClusterSpec.of(job.getOptions()).ifPresent(spec -> {
                    list.compute(spec.jobManagerInstanceType(), (k, n) -> zeroIfNull(n) + 1);
                    list.compute(spec.taskManagerInstanceType(), (k, n) -> zeroIfNull(n) + spec.taskManagers());
                });
            } catch (IllegalArgumentException ignored) {
                // number_task_managers illisible : refusé à la création ; un job écrit avant reste en local.
            }
        } else if (jobOptions instanceof SparkOptions o) {
            // Spark LOCAL (D1, 2026-09-29) : un seul pod, celui d'instanceType, déjà compté plus haut.
            // Spark DISTRIBUÉ (numberExecutors >= 2, 2026-10-10, ADR 0047) : les workers existent, ils se
            // facturent à la taille de executorInstanceType (à défaut instanceType), plafonnés comme à
            // l'exécution (SparkDistributedMode). Le master, de taille fixe, n'est pas facturé.
            // Compté plus bas, par la spec partagée (SparkClusterSpec).
        } else if (jobOptions instanceof RayOptions) {
            // Ray LOCAL (D1, v1.1) : un seul pod, celui d'instanceType, déjà compté plus haut.
        }
        // Spark distribué : spark, et depuis l'ADR 0105 (lot H7) hive et apachesqoop — la MÊME spec que les quotas.
        graal.systems.system.SparkClusterSpec.of(job.getOptions())
                .ifPresent(spec -> list.compute(spec.executorInstanceType(), (k, n) -> zeroIfNull(n) + spec.executors()));
        return list;
    }

    /**
     * TensorFlow, PyTorch, XGBoost, MXNet (ADR 0048) : UN Job indexé de {@code pods} pods, tous au type
     * d'instance des membres (à défaut, {@code instanceType}). On facture ce qui tourne : ni maître ni
     * serveur à part, et le pod principal n'est pas compté une seconde fois.
     */
    static Map<String, Integer> distributedInstanceTypes(Options options) {
        Map<String, Integer> list = new HashMap<>();
        try {
            DistributedTraining training = DistributedTraining.of(options).orElseThrow();
            String type = training.instanceType() != null ? training.instanceType() : options.getInstanceType();
            list.put(type, training.pods());
        } catch (IllegalArgumentException e) {
            // Un job stocké avant la borne de numberReplicas : son pod principal, comme avant.
            list.put(options.getInstanceType(), 1);
        }
        return list;
    }

    private static int zeroIfNull(Integer n) {
        return n == null ? 0 : n.intValue();
    }

    @Override
    public Flux<Event> findJobRunEventsForObjectTypeAndId(Tenant tenant, Job job, JobRun run, String objectType, String objectId) {
        return this.rbacService.doIfAnyPermissions(tenant, List.of(
                        Scope.of(CommonActions.JOB, job.getId(), CommonActions.JOB_READ),
                        Scope.of(CommonActions.PROJECT, job.getProjectId(), CommonActions.JOB_READ)
                ),
                this.eventRepositoryAdapter.findEventsForObjectTypeAndId(tenant, objectType, objectId).collectList()
        ).flatMapMany(e -> Flux.fromIterable(e));
    }

    @Override
    public Flux<Event> findWorkflowRunEventsForObjectTypeAndId(Tenant tenant, Workflow workflow, WorkflowRun run, String objectType, String objectId) {
        return this.rbacService.doIfAnyPermissions(tenant, List.of(
                        Scope.of(CommonActions.WORKFLOW, workflow.getId(), CommonActions.WORKFLOW_READ),
                        Scope.of(CommonActions.PROJECT, workflow.getProjectId(), CommonActions.WORKFLOW_READ)
                ),
                this.eventRepositoryAdapter.findEventsForObjectTypeAndId(tenant, objectType, objectId).collectList()
        ).flatMapMany(e -> Flux.fromIterable(e));
    }

    /**
     * Les résultats qu'un run a publiés (ligne {@code GRAAL_RUN_RESULTS} de son journal, relue par
     * l'ordonnanceur à la fin du Job : dbt, dask) passent de l'événement de fin aux métadonnées du run,
     * sous {@code results} — lisibles par {@code GET /jobs/{id}/runs/{id}}, sans opération de contrat
     * nouvelle. Visible pour les tests.
     */
    static void copyResults(Event event, JobRun run) {
        Object results = event.getMetadata() == null ? null : event.getMetadata().any().get(RUN_RESULTS);
        if (results == null) {
            return;
        }
        if (run.getMetadata() == null) {
            run.setMetadata(new Metadata());
        }
        run.getMetadata().set(RUN_RESULTS, results);
    }

    /** Retire de l'événement les artefacts du run (lot L07) et les rend ; {@code null} s'il n'y en a pas. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> takeArtifacts(Event event) {
        if (event.getMetadata() == null) {
            return null;
        }
        Object artifacts = event.getMetadata().any().remove(graal.systems.system.port.LineageManagerInputPort.ARTIFACTS);
        return artifacts instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }

    /**
     * Lots L3 et L4 : retire de l'événement la fin du journal et le rapport d'exécution (gros : ils ne sont pas
     * rangés avec l'événement) ; {@code [journal, rapport]}, chacun {@code null} s'il manque.
     */
    @SuppressWarnings("unchecked")
    static Object[] takeRetained(Event event) {
        if (event.getMetadata() == null) {
            return new Object[]{null, null};
        }
        Object journal = event.getMetadata().any().remove(graal.systems.system.port.RunRetentionManagerInputPort.LOG);
        Object report = event.getMetadata().any().remove(graal.systems.system.port.RunRetentionManagerInputPort.REPORT);
        return new Object[]{journal instanceof String s ? s : null, report instanceof Map<?, ?> m ? (Map<String, Object>) m : null};
    }

    /** Lots L3 et L4 : à la fin du run seulement, isolé comme les autres effets (un échec ne touche pas le statut). */
    @SuppressWarnings("unchecked")
    private Mono<Void> recordRetained(Tenant tenant, Event event, JobRun run, Object[] retained) {
        if (!(COMPLETE.equalsIgnoreCase(event.getType()) || FAILED.equalsIgnoreCase(event.getType()))
                || (retained[0] == null && retained[1] == null)) {
            return Mono.empty();
        }
        return this.runRetentionManagerInputPort.record(tenant, run, (String) retained[0], (Map<String, Object>) retained[1])
                .onErrorResume(t -> {
                    log.error("Can not keep the log and report of a run", t);
                    return Mono.empty();
                });
    }

    /**
     * Lot L07 : ce que le run a déclaré (lignage OpenLineage, rapport qualité, aperçu) part à son
     * stockage, à la fin du run seulement. Isolé comme les autres effets : un échec ne touche ni le
     * statut du run ni l'usage facturé.
     */
    private Mono<Void> recordArtifacts(Tenant tenant, Event event, Job job, JobRun run, Map<String, Object> artifacts) {
        if (!(COMPLETE.equalsIgnoreCase(event.getType()) || FAILED.equalsIgnoreCase(event.getType()))) {
            return Mono.empty();
        }
        Object preview = artifacts == null ? null : artifacts.get(graal.systems.system.port.LineageManagerInputPort.PREVIEW);
        @SuppressWarnings("unchecked")
        Mono<Void> previewDone = this.lowCodePreviewManagerInputPort.completePreview(tenant, run, event.getType(),
                        preview instanceof Map<?, ?> m ? (Map<String, Object>) m : null)
                .onErrorResume(t -> {
                    log.error("Can not record the preview of a run", t);
                    return Mono.empty();
                });
        // 2026-10-19 : la fin de TOUT run passe par le lignage, artefacts ou non — c'est lui qui demande la
        // synchronisation du catalogue avec Iceberg (une table écrite par Trino, Spark ou PyIceberg, sans
        // ligne GRAAL_OPENLINEAGE, n'entrait jamais au catalogue). Sans artefact, il n'écrit rien d'autre.
        return Mono.when(previewDone, Mono.defer(() -> this.lineageManagerInputPort.recordRun(tenant, job, run, event.getType(),
                        artifacts == null ? Map.of() : artifacts))
                .onErrorResume(t -> {
                    log.error("Can not record run artifacts", t);
                    return Mono.empty();
                }));
    }

    /**
     * ADR 0111 : la durée du run, calculée par le SERVEUR à la fin (démarrage effectif, à défaut création, jusqu'à
     * l'heure de l'événement), rangée dans {@code metadata.duration_seconds}. Visible pour les tests.
     */
    static void copyDuration(Event event, JobRun run, Instant now) {
        if (!RunStatuses.isFinishingEvent(event.getType())) {
            return;
        }
        Instant start = run.getStartedAt() != null ? run.getStartedAt() : run.getCreated();
        Instant end = event.getAt() != null ? event.getAt() : now;
        if (start == null || end == null || end.isBefore(start)) {
            return;
        }
        if (run.getMetadata() == null) {
            run.setMetadata(new Metadata());
        }
        run.getMetadata().set("duration_seconds", Duration.between(start, end).toMillis() / 1000.0);
    }

    private graal.systems.system.adapter.InstanceTypeRepositoryAdapter instanceTypeRepositoryAdapter;

    @Autowired(required = false)
    public void setInstanceTypeRepositoryAdapter(graal.systems.system.adapter.InstanceTypeRepositoryAdapter instanceTypeRepositoryAdapter) {
        this.instanceTypeRepositoryAdapter = instanceTypeRepositoryAdapter;
    }

    /**
     * ADR 0111 : les mesures du run, à la fin GARDÉE seulement : celles de la plateforme (durée, attente, coeur-heures,
     * Gio-heures) puis celles que le run a déclarées (jamais un nom {@code run.*}). Isolé comme les autres effets.
     */
    private Mono<Void> recordMeasures(Tenant tenant, Event event, Job job, JobRun run, Map<String, Object> artifacts, Instant now) {
        if (!(COMPLETE.equalsIgnoreCase(event.getType()) || FAILED.equalsIgnoreCase(event.getType()))) {
            return Mono.empty();
        }
        Instant ended = event.getAt() != null ? event.getAt() : now;
        List<graal.systems.system.RunMeasure> points = new java.util.ArrayList<>();
        Instant started = run.getStartedAt();
        Instant begin = started != null ? started : run.getCreated();
        if (begin != null && !ended.isBefore(begin)) {
            points.add(new graal.systems.system.RunMeasure(graal.systems.system.RunMeasures.DURATION,
                    Duration.between(begin, ended).toMillis() / 1000.0, "seconds", new java.util.LinkedHashMap<>()));
        }
        if (started != null && run.getCreated() != null && !started.isBefore(run.getCreated())) {
            points.add(new graal.systems.system.RunMeasure(graal.systems.system.RunMeasures.QUEUE,
                    Duration.between(run.getCreated(), started).toMillis() / 1000.0, "seconds", new java.util.LinkedHashMap<>()));
        }
        if (artifacts != null && artifacts.get(graal.systems.system.RunMeasures.ARTIFACT) instanceof graal.systems.system.RunMeasures.Declared declared) {
            declared.points().stream().filter(p -> !p.getName().startsWith("run.")).forEach(points::add);
        }
        Mono<List<graal.systems.system.RunMeasure>> withResources = Mono.just(points);
        if (this.instanceTypeRepositoryAdapter != null && started != null) {
            List<Usage> usages = RunUsage.usages(job, run, job.getId(), run.getId(), started, ended);
            withResources = Flux.fromIterable(usages).concatMap(u -> this.instanceTypeRepositoryAdapter
                            .findInstanceTypeById(tenant, u.getProductReference())
                            .map(t -> new double[]{u.getQuantity() / 60.0 * t.getCpus(),
                                    t.getMemory() == null ? 0 : u.getQuantity() / 60.0 * t.getMemory().toBytes() / (1024.0 * 1024 * 1024)}))
                    .collectList().map(list -> {
                        double cpu = list.stream().mapToDouble(a -> a[0]).sum();
                        double mem = list.stream().mapToDouble(a -> a[1]).sum();
                        if (!list.isEmpty()) {
                            points.add(new graal.systems.system.RunMeasure(graal.systems.system.RunMeasures.CPU, cpu, "core_hours", new java.util.LinkedHashMap<>()));
                            points.add(new graal.systems.system.RunMeasure(graal.systems.system.RunMeasures.MEMORY, mem, "gib_hours", new java.util.LinkedHashMap<>()));
                        }
                        return points;
                    }).onErrorReturn(points);
        }
        return withResources
                .flatMap(list -> this.runRetentionManagerInputPort.recordMeasures(tenant, run, list, ended))
                .onErrorResume(t -> {
                    log.error("Can not record the measures of a run", t);
                    return Mono.empty();
                });
    }

    /** La clé des résultats d'un run, dans l'événement de fin et dans le run. */
    static final String RUN_RESULTS = "results";

    /**
     * ADR 0097 : la fin RÉUSSIE d'un run de construction d'image épingle l'image produite dans sa version. Par
     * fournisseur (le domaine des runtimes dépend du gestionnaire de jobs, qui dépend de celui-ci), facultatif ;
     * isolé comme les autres effets.
     */
    private org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.RuntimeBuildResultsPort> runtimeBuildResults;

    @Autowired(required = false)
    public void setRuntimeBuildResults(org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.RuntimeBuildResultsPort> runtimeBuildResults) {
        this.runtimeBuildResults = runtimeBuildResults;
    }

    @SuppressWarnings("unchecked")
    Mono<Void> recordRuntimeBuild(Tenant tenant, Event event, Job job, JobRun run) {
        if (this.runtimeBuildResults == null || !COMPLETE.equalsIgnoreCase(event.getType())
                || job == null || !(job.getOptions() instanceof graal.systems.system.RuntimeOptions)) {
            return Mono.empty();
        }
        Object results = event.getMetadata() == null ? null : event.getMetadata().any().get(RUN_RESULTS);
        graal.systems.system.port.RuntimeBuildResultsPort port = this.runtimeBuildResults.getIfAvailable();
        if (port == null || !(results instanceof Map<?, ?> map)) {
            return Mono.empty();
        }
        return Mono.defer(() -> port.recordBuild(tenant, job, run, (Map<String, Object>) map))
                .onErrorResume(t -> {
                    log.error("Can not record the image of a runtime build", t);
                    return Mono.empty();
                });
    }

    /**
     * Les métriques de fin de run ({@code graal.runs.finished}, {@code .duration}, {@code .queue}). Par
     * setter et facultatif : les tests construisent ce gestionnaire avec ses arguments positionnels.
     */
    private RunMetrics runMetrics = new RunMetrics(null);

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.runMetrics = new RunMetrics(meterRegistry);
    }

    /** Le span {@code graal.trace.run.event} ; facultatif (tests construits à la main : aucun span). */
    private ObservationRegistry observationRegistry = ObservationRegistry.NOOP;

    @Autowired(required = false)
    public void setObservationRegistry(ObservationRegistry observationRegistry) {
        this.observationRegistry = observationRegistry;
    }

    /**
     * La fin d'un run, comptée UNE fois : {@link #createEvent} n'arrive ici que si l'événement vient
     * d'être inséré ({@code createUniqueEventForObjectTypeAndId}) — le doublon d'un second watcher, ou
     * d'un rejeu, s'arrête avant. Durée : de la création du run à l'événement de fin ; attente : de la
     * création à l'événement {@code started}, s'il existe. Ne fait jamais échouer l'événement.
     */
    Mono<Void> recordFinished(Tenant tenant, Event event, Job job, JobRun run) {
        if (!(COMPLETE.equalsIgnoreCase(event.getType()) || FAILED.equalsIgnoreCase(event.getType()))) {
            return Mono.empty();
        }
        String status = COMPLETE.equalsIgnoreCase(event.getType()) ? COMPLETE : FAILED;
        Instant ended = event.getAt() != null ? event.getAt() : this.instantFactory.now();
        return Mono.defer(() -> this.eventRepositoryAdapter.findEventsForObjectTypeAndId(tenant, event.getObjectType(), event.getObjectId())
                        .filter(e -> STARTED.equalsIgnoreCase(e.getType()) && e.getAt() != null)
                        .map(Event::getAt)
                        .next())
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .onErrorResume(t -> {
                    log.warn("Run {} : début introuvable pour la métrique d'attente ({})", event.getObjectId(), t.toString());
                    return Mono.just(Optional.empty());
                })
                .doOnNext(started -> this.runMetrics.finished(RunMetrics.type(job), status, run.getCreated(), started.orElse(null), ended))
                .then();
    }

    @Override
    public Mono<Event> createEventForObjectTypeAndId(Tenant tenant, Event event) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .flatMap(a -> {
                    InternalAuthentication authentication = (InternalAuthentication) a;

                    // Seul l'appel INTERNE de la plateforme écrit un événement de run (2026-10-03) : avant,
                    // tout jeton machine du realm admin passait, rôle platform-admin ou non (même faiblesse
                    // que le catalogue des runtimes).
                    return this.rbacService.isPlatformAdministrator()
                            .flatMap(admin -> admin ? createEvent(tenant, event)
                                    : Mono.<Event>error(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException()));
                });
    }

    /**
     * Un événement de RUN est observé ({@code graal.trace.run.event}) : son type en attribut faible
     * cardinalité, le run et le locataire en attributs du span. Les autres passent tels quels.
     */
    private Mono<Event> createEvent(Tenant tenant, Event event) {
        if (!"run".equalsIgnoreCase(event.getObjectType())) {
            return recordEvent(tenant, event);
        }
        return GraalObservations.observe(this.observationRegistry, GraalObservations.RUN_EVENT, "run event",
                KeyValues.of(GraalObservations.kv("graal.event.type", event.getType())),
                KeyValues.of(GraalObservations.kv(GraalObservations.RUN_ID, event.getObjectId()),
                        GraalObservations.kv(GraalObservations.TENANT_ID, tenant == null ? null : tenant.getId())),
                null, null, () -> recordEvent(tenant, event));
    }

    private Mono<Event> recordEvent(Tenant tenant, Event event) {
        log.debug("Create event {} for {}/{}", event, tenant.getName(), tenant.getId());
        // Les artefacts d'un run (lignage, qualité, aperçu ; lot L07) ne sont PAS rangés avec
        // l'événement : ils vont à leur propre stockage (processEvent), l'événement reste léger.
        Map<String, Object> artifacts = takeArtifacts(event);
        Object[] retained = takeRetained(event);
        return this.eventRepositoryAdapter.createUniqueEventForObjectTypeAndId(tenant, event)
                .flatMap(e -> {
                    String objectType = event.getObjectType();
                    String objectId = event.getObjectId();

                    if ("run".equalsIgnoreCase(objectType)) {
                        String jobId = (String) event.getMetadata().any().get(JOB_ID);
                        String status = (String) event.getMetadata().any().get("status");
                        Instant now = this.instantFactory.now();

                        return this.jobRepositoryAdapter.findJobByJobId(tenant, jobId)
                                .flatMap(job -> this.jobRepositoryAdapter.findRunByJobIdAndRunId(tenant, jobId, objectId)
                                        .flatMap(run -> {
                                            if (rewritesTerminal(run.getStatus(), status)) {
                                                // ADR 0085 : un run FINI ne se réécrit pas — ni statut, ni usage,
                                                // ni notification. L'événement reste dans la frise.
                                                log.info("Run {}/{} déjà {} : événement {} (statut {}) sans effet",
                                                        jobId, objectId, run.getStatus(), event.getType(), status);
                                                return Mono.empty();
                                            }
                                            String before = run.getStatus();
                                            // 2026-11-26 : le statut terminal n'est posé QUE par l'événement qui finit le run,
                                            // celui qui porte ses résultats, artefacts et raison (statusOf).
                                            run.setStatus(statusOf(event.getType(), status, before));
                                            run.setUpdated(now);
                                            markStarted(event, run, now);
                                            copyResults(event, run);
                                            copyDuration(event, run, now);
                                            // #1048 : la raison NOMMÉE d'un échec (durée max, Kerberos, device) lisible sur le run.
                                            graal.systems.system.RunFailures.copy(event, run);
                                            // ADR 0071, addendum du 2026-11-04 : le résultat (nettoyé) d'un run de test de
                                            // connexion, écrit avec le statut terminal ; le gestionnaire du test le relit.
                                            // ADR 0114, K4 : sans ligne de sonde, la raison Kerberos NOMMÉE de l'échec.
                                            graal.systems.system.ConnectionTestRuns.copyResult(artifacts, run,
                                                    event.getMetadata() == null ? null : event.getMetadata().any().get("reason"));
                                            boolean finishing = RunStatuses.isFinishingEvent(event.getType());
                                            // Revue sécurité (2026-10-19) : UNE instruction conditionnelle décide.
                                            // Un run déjà FINI (finished_at posé) ne se réécrit plus, même au même
                                            // statut : un device qui renvoie « complete » N fois (nouvel id, nouvel
                                            // at) ne relance ni résultats, ni usage, ni onSuccess, ni déclencheurs ;
                                            // deux répliques qui traitent deux événements de fin n'en gagnent qu'un.
                                            // La séquence du watcher (prestop, statut non terminal, puis complete) passe :
                                            // prestop ne finit pas le run.
                                            return this.jobRepositoryAdapter.transitionRun(tenant, job, run, finishing)
                                                    .flatMap(written -> {
                                                        if (!written) {
                                                            log.info("Run {}/{} déjà fini (ou {}) : événement {} (statut {}) sans effet",
                                                                    jobId, objectId, before, event.getType(), status);
                                                            return Mono.<Object>empty();
                                                        }
                                                        if (this.slaMetrics != null) {
                                                            this.slaMetrics.recordRun(tenant.getId(), job.getProjectId(), job.getId(), status, run.getCreated(), now);
                                                        }
                                                        return recordFinished(tenant, event, job, run)
                                                                .then(recordRuntimeBuild(tenant, event, job, run))
                                                                .then(processEvent(tenant, event, job, run, objectId, jobId))
                                                                .then(recordArtifacts(tenant, event, job, run, artifacts))
                                                                .then(recordMeasures(tenant, event, job, run, artifacts, now))
                                                                .then(recordRetained(tenant, event, run, retained))
                                                                .then(notify(tenant, e, job, run))
                                                                .then(triggers(tenant, e, "job", jobId, objectId, status, run.getMetadata()));
                                                    });
                                        })
                                ).thenReturn(e);
                    } else if ("workflowrun".equalsIgnoreCase(objectType)) {
                        String workflowId = (String) event.getMetadata().any().get("workflow_id");
                        String status = (String) event.getMetadata().any().get("status");
                        String step = (String) event.getMetadata().any().get("step");

                        // Don't update run if event is related to a step
                        if (StringUtils.isNotEmpty(step)) {
                            return Mono.just(e);
                        }
                        Instant now = this.instantFactory.now();

                        return this.workflowRepositoryAdapter.findWorkflowById(tenant, workflowId)
                                .flatMap(workflow -> this.workflowRepositoryAdapter.findRunByWorkflowIdAndRunId(tenant, workflowId, objectId)
                                        .flatMap(run -> {
                                            if (rewritesTerminal(run.getStatus(), status)) {
                                                log.info("Run de workflow {}/{} déjà {} : événement {} (statut {}) sans effet",
                                                        workflowId, objectId, run.getStatus(), event.getType(), status);
                                                return Mono.empty();
                                            }
                                            run.setStatus(status);
                                            run.setUpdated(now);
                                            // Mono.when + un onErrorResume par effet, comme processEvent : un Mono.zip de
                                            // Mono<Void> s'arrêtait au premier vide et ANNULAIT l'autre effet — l'alerte
                                            // (on_failure) d'un workflow ne partait pas (2026-10-10, registre F3.10).
                                            return this.workflowRepositoryAdapter.updateRun(tenant, workflow, run)
                                                    .then(Mono.when(
                                                            createWorkflowNotification(event, tenant, workflow, run)
                                                                    .onErrorResume(t -> {
                                                                        log.error("Can not create notification", t);
                                                                        return Mono.empty();
                                                                    }),
                                                            notify(tenant, e, workflow, run)
                                                                    .onErrorResume(t -> {
                                                                        log.error("Can not notify the workflow destinations", t);
                                                                        return Mono.empty();
                                                                    }),
                                                            triggers(tenant, e, "workflow", workflowId, objectId, status, run.getMetadata())));
                                        })
                                ).thenReturn(e);
                    }
                    return Mono.just(e);
                });
    }

    /**
     * Le statut qu'un événement de run écrit (2026-11-26) : un statut TERMINAL n'est écrit que par un événement qui FINIT
     * le run ({@link RunStatuses#FINISHING_EVENTS}), parce que c'est lui qui porte les résultats ({@code GRAAL_RUN_RESULTS}),
     * les artefacts (résultat d'un test de connexion) et la raison d'un échec, écrits par la MÊME mise à jour
     * ({@code transitionRun}). Un autre événement qui annonce un statut terminal (le {@code prestop} d'une réplique d'avant
     * ce correctif, un appel {@code POST …/events}) garde le statut courant, ou {@code running} : avant, {@code prestop}
     * posait {@code complete} et un client qui lisait le run à ce moment-là n'y trouvait pas les résultats, écrits par
     * l'événement suivant (1 fois sur 6 sur dev, {@code dev/smoke/k2-dev.sh}, 2026-11-26). Visible pour les tests.
     */
    static String statusOf(String type, String status, String current) {
        if (status == null || RunStatuses.isFinishingEvent(type) || !RunStatuses.isTerminal(status)) {
            return status;
        }
        return RunStatuses.isTerminal(current) ? current : "running";
    }

    /**
     * La garde des transitions (ADR 0085, lot E1) : un run dans un statut TERMINAL
     * ({@link JobManager#TERMINAL}) ne passe pas à un AUTRE statut. Un événement du même statut passe
     * (le watcher Kubernetes émettait {@code prestop} puis {@code complete}, tous deux au statut
     * {@code complete} ; depuis le 2026-11-26 {@code prestop} est au statut {@code running}, voir {@link #statusOf}). Avant, rien ne l'empêchait : un
     * {@code running} rejoué par un device après un {@code killed} ressuscitait le run.
     */
    static boolean rewritesTerminal(String current, String next) {
        if (current == null || next == null) {
            return false;
        }
        String now = current.toLowerCase(java.util.Locale.ROOT);
        return RunStatuses.isTerminal(now) && !now.equals(next.toLowerCase(java.util.Locale.ROOT));
    }

    /**
     * Les deux effets d'un evenement de run : l'usage d'instance et la notification.
     *
     * <p><strong>Pas d'usage d'egress (2026-10-19).</strong> Le trafic sortant n'est pas mesure :
     * la seule source, {@code s_system.resource_usage}, ne porte que {@code cpu} et {@code memory}
     * ({@link graal.systems.system.ResourceMetrics}). Demander la serie {@code egress} levait donc
     * un 400 a CHAQUE fin de run, journalise en ERROR avec sa pile, et rien n'etait facture. L'appel
     * est retire ; {@code ProductType.EGRESS} reste pour la tarification. Ecart consigne au registre
     * ({@code docs/strategie/registre-des-ecarts.md}, F8.13).</p>
     *
     * <h2>Deux defauts imbriques, et le second perdait des donnees de facturation</h2>
     *
     * <p>Cette methode s'ecrivait {@code Mono.zip(a.onErrorContinue(…), b.onErrorContinue(…),
     * c.onErrorContinue(…))}. Les deux operateurs y sont faux :</p>
     *
     * <ol>
     *   <li><strong>{@code Mono.zip} sur des {@code Mono<Void>} n'attend PAS les trois.</strong> Un
     *   {@code Mono<Void>} se termine <em>sans emettre</em> ; or {@code zip} a besoin d'une valeur de
     *   chaque source, donc des que la PREMIERE se termine a vide il <strong>annule les autres</strong>
     *   et se termine a vide. Les trois effets ne partaient ensemble que par chance — quand les trois
     *   s'abonnaient avant que l'une ne finisse. L'operateur qui dit « attends que ces trois
     *   {@code Mono<Void>} soient finis » est {@link Mono#when}.</li>
     *
     *   <li><strong>{@code onErrorContinue} ne rattrape rien ici.</strong> Ce n'est pas un
     *   {@code catch} : c'est un indice pose dans le contexte, que seuls certains operateurs en amont
     *   savent lire ({@code map}, {@code filter}, {@code flatMap} sous conditions). Une erreur qui
     *   remonte d'un adaptateur termine le {@code Mono} malgre lui. Le meme piege est deja documente
     *   dans {@code backend/CLAUDE.md} pour {@code createUser}/{@code createIdentity} : la reponse est
     *   {@code onErrorResume}.</li>
     * </ol>
     *
     * <p><strong>Ce que les deux faisaient ensemble</strong>, mesure le 2026-09-27 sur la boucle
     * locale : {@code metrics} est un des quatre ports SANS adaptateur, donc
     * {@code getMetricsForRun} leve {@code FeatureDisabledException: feature_disabled: metrics} a
     * <em>chaque</em> evenement {@code complete}. L'erreur n'etait pas rattrapee, {@code zip}
     * annulait donc l'usage d'instance <strong>en cours d'ecriture</strong>, et le run se terminait
     * sans aucun usage. Aleatoire par construction : sur quatre runs identiques, trois ecrivaient
     * l'usage en 158 ms et le quatrieme n'en avait aucun, meme apres 23 s d'attente. Autrement dit
     * <strong>une fonction coupee faisait perdre de la facturation, au hasard</strong> — ce que la
     * regle 2 du depot interdit : un 501 dit « c'est eteint », il ne casse pas ce qui l'entoure.</p>
     *
     * <p>Chaque effet est donc isole par son propre {@code onErrorResume} : il journalise et rend
     * {@code Mono.empty()}, donc {@code when} ne voit jamais d'erreur et n'annule personne. Le type
     * de retour passe de {@code Mono<Tuple3<Void, Void, Void>>} a {@code Mono<Void>} : le tuple ne
     * pouvait de toute facon <strong>jamais</strong> etre emis, ses trois composantes etant des
     * {@code Void}.</p>
     */
    public Mono<Void> processEvent(Tenant tenant, Event event, Job job, JobRun run, String objectId, String jobId) {
        if (StringUtils.isNotBlank(run.getDeviceId()) && StringUtils.isBlank(run.getInfrastructureId())) {
            // ADR 0085 : un run sur DEVICE tourne sur le matériel du client, pas sur une instance de la
            // plateforme — ni usage d'instance, ni egress (aucune infrastructure à mesurer). La notification
            // reste. Le protocole v1 liste les effets : résultats, artefacts, notifications, déclencheurs.
            return createJobNotification(event, tenant, job, run)
                    .onErrorResume(t -> {
                        log.error("Can not create notification", t);
                        return Mono.empty();
                    });
        }
        return Mono.when(
                createInstanceUsage(event, tenant, objectId, jobId, job, run)
                        .onErrorResume(t -> {
                            log.error("Can not create instance usage", t);
                            return Mono.empty();
                        }),
                createJobNotification(event, tenant, job, run)
                        .onErrorResume(t -> {
                            log.error("Can not create notification", t);
                            return Mono.empty();
                        })
        );
    }

    private Mono<Void> createJobNotification(Event event, Tenant tenant, Job job, JobRun run) {
        log.debug("Create job notification {} for {} ({}/{})", event, run.getOwner(), tenant.getName(), tenant.getId());
        if (FAILED.equalsIgnoreCase(event.getType())) {
            return this.notificationRepositoryAdapter.failedJobRun(tenant, run.getOwner(), job, run);
        } else if (COMPLETE.equalsIgnoreCase(event.getType())) {
            return this.notificationRepositoryAdapter.completeJobRun(tenant, run.getOwner(), job, run);
        } else if (STARTED.equalsIgnoreCase(event.getType())) {
            return this.notificationRepositoryAdapter.startedJobRun(tenant, run.getOwner(), job, run);
        }
        return Mono.just(event).then();
    }

    private Mono<Void> createWorkflowNotification(Event event, Tenant tenant, Workflow workflow, WorkflowRun run) {
        log.debug("Create workflow notification {} for {} ({}/{})", event, run.getOwner(), tenant.getName(), tenant.getId());
        if (FAILED.equalsIgnoreCase(event.getType())) {
            return this.notificationRepositoryAdapter.failedWorkflowRun(tenant, run.getOwner(), workflow, run);
        } else if (COMPLETE.equalsIgnoreCase(event.getType())) {
            return this.notificationRepositoryAdapter.completeWorkflowRun(tenant, run.getOwner(), workflow, run);
        } else if (STARTED.equalsIgnoreCase(event.getType())) {
            return this.notificationRepositoryAdapter.startedWorkflowRun(tenant, run.getOwner(), workflow, run);
        }
        return Mono.just(event).then();
    }

    /**
     * Le démarrage EFFECTIF du run (2026-10-26) : l'événement {@code started} — conteneur principal lancé
     * ({@code RunEventWatcher}), requête partie ({@code SqlJobRunner}), run du device en marche (edge). PAS
     * {@code prestart} : le Job existe mais le pod attend encore (file, image, Pending), alors que le statut
     * est déjà {@code running}. Posé une fois : un second {@code started} (pod relancé) ne le déplace pas, et
     * {@code transitionRun} l'écrit par {@code coalesce}.
     */
    static void markStarted(Event event, JobRun run, Instant now) {
        if (STARTED.equalsIgnoreCase(event.getType()) && run.getStartedAt() == null) {
            run.setStartedAt(event.getAt() != null ? event.getAt() : now);
        }
    }

    /**
     * L'usage d'instance d'un run fini ({@code complete}/{@code failed}) : de son démarrage effectif à sa
     * fin ({@link RunUsage}). La fin est l'heure de l'événement (celle du cluster, comme le démarrage), à
     * défaut maintenant. Sans démarrage connu : 0 minute, aucune ligne.
     */
    public Mono<Void> createInstanceUsage(Event event, Tenant tenant, String objectId, String jobId, Job job, JobRun run) {
        if (FAILED.equalsIgnoreCase(event.getType()) || COMPLETE.equalsIgnoreCase(event.getType())) {
            Instant ended = event.getAt() != null ? event.getAt() : this.instantFactory.now();
            return startedOf(tenant, objectId, run).flatMap(started -> yarnContainers(tenant, objectId).flatMap(containers -> {
                List<Usage> usages = new java.util.ArrayList<>(RunUsage.usages(job, run, jobId, objectId, started.orElse(null), ended));
                usages.addAll(RunUsage.containerUsages(job, run, jobId, objectId, containers, started.orElse(null), ended));
                if (usages.isEmpty()) {
                    log.info("Run {}/{} ({}) : aucun usage d'instance — démarrage {}, fin {}", jobId, objectId, event.getType(),
                            started.map(Instant::toString).orElse("inconnu"), ended);
                    return Mono.<Void>empty();
                }
                log.debug("Create instance usage {} ({}/{}) : {}", event, tenant.getName(), tenant.getId(), usages);
                return this.usageRepositoryAdapter.createUsages(tenant, usages).then();
            }));
        }
        return Mono.just(event).then();
    }

    /** ADR 0105, lot H7 : les conteneurs YARN réservés par le run (absent des tests qui construisent ce gestionnaire). */
    private graal.systems.system.adapter.YarnContainerRepositoryAdapter yarnContainerRepositoryAdapter;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setYarnContainerRepositoryAdapter(graal.systems.system.adapter.YarnContainerRepositoryAdapter adapter) {
        this.yarnContainerRepositoryAdapter = adapter;
    }

    private Mono<List<graal.systems.system.YarnContainer>> yarnContainers(Tenant tenant, String runId) {
        return this.yarnContainerRepositoryAdapter == null ? Mono.just(List.of())
                : this.yarnContainerRepositoryAdapter.findByRuns(tenant, List.of(runId)).collectList();
    }

    /**
     * Le démarrage du run : sa colonne {@code started_at}, à défaut (run démarré pendant le déploiement qui
     * l'a ajoutée, par une réplique d'avant) son événement {@code started} déjà écrit. Aucun des deux : vide.
     */
    private Mono<Optional<Instant>> startedOf(Tenant tenant, String runId, JobRun run) {
        if (run.getStartedAt() != null) {
            return Mono.just(Optional.of(run.getStartedAt()));
        }
        return Mono.defer(() -> this.eventRepositoryAdapter.findEventsForObjectTypeAndId(tenant, "run", runId)
                        .filter(e -> STARTED.equalsIgnoreCase(e.getType()) && e.getAt() != null)
                        .map(Event::getAt)
                        .next())
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty());
    }

    /**
     * Les déclencheurs {@code run_completed} qui écoutent cette source (2026-10-10, F3.11). Une fois par
     * événement de FIN : l'événement vient d'être inséré par {@code createUniqueEventForObjectTypeAndId},
     * le doublon d'un second watcher n'arrive jamais jusqu'ici. Un échec n'arrête rien.
     */
    @lombok.Setter
    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private graal.systems.system.port.TriggerManagerInputPort triggerManagerInputPort;

    Mono<Void> triggers(Tenant tenant, Event e, String kind, String sourceId, String runId, String status, graal.systems.core.Metadata metadata) {
        if (this.triggerManagerInputPort == null || !(FAILED.equalsIgnoreCase(e.getType()) || COMPLETE.equalsIgnoreCase(e.getType()))) {
            return Mono.empty();
        }
        return this.triggerManagerInputPort.onRunFinished(tenant, kind, sourceId, runId, status == null ? e.getType() : status,
                        TriggerManager.depth(metadata))
                .onErrorResume(t -> {
                    log.error("Can not evaluate the triggers of {} {}", kind, sourceId, t);
                    return Mono.empty();
                });
    }

    // Visible du paquet pour EventManagerTests : les destinations d'un WORKFLOW (2026-10-10).
    Mono<Void> notify(Tenant tenant, Event e, Workflow workflow, WorkflowRun run) {
        return Mono.fromRunnable(() -> {
            Notifications notifications = workflow.getNotifications();
            if (notifications != null) {
                if (STARTED.equalsIgnoreCase(e.getType())) {
                    this.notificationManagerInputPort.onStart(notifications.getOnStart(), tenant, workflow, run);
                } else if (FAILED.equalsIgnoreCase(e.getType())) {
                    this.notificationManagerInputPort.onFailure(notifications.getOnFailure(), tenant, workflow, run);
                } else if (COMPLETE.equalsIgnoreCase(e.getType())) {
                    this.notificationManagerInputPort.onSuccess(notifications.getOnSuccess(), tenant, workflow, run);
                }
            }
        }).subscribeOn(Schedulers.boundedElastic()).then();
    }

    // Visible du paquet pour EventManagerTests : un échec notifiait par onSuccess jusqu'au 2026-10-02.
    Mono<Object> notify(Tenant tenant, Event e, Job job, JobRun run) {
        return Mono.fromCallable(() -> {
            Notifications notifications = job.getNotifications();
            if (notifications != null) {
                if (STARTED.equalsIgnoreCase(e.getType())) {
                    this.notificationManagerInputPort.onStart(notifications.getOnStart(), tenant, job, run);
                } else if (FAILED.equalsIgnoreCase(e.getType())) {
                    this.notificationManagerInputPort.onFailure(notifications.getOnFailure(), tenant, job, run);
                } else if (COMPLETE.equalsIgnoreCase(e.getType())) {
                    this.notificationManagerInputPort.onSuccess(notifications.getOnSuccess(), tenant, job, run);
                }
            }
            return null;
        }).subscribeOn(Schedulers.boundedElastic());
    }
}

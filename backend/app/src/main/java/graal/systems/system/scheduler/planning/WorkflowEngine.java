// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning;

import graal.systems.core.Metadata;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.core.metrics.GraalMeter;
import graal.systems.core.metrics.GraalObservations;
import io.micrometer.common.KeyValues;
import io.micrometer.observation.ObservationRegistry;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.LocalReplicaBus;
import graal.systems.jdbc.cluster.ReplicaBus;
import graal.systems.system.ApprovalTask;
import graal.systems.system.ConditionTask;
import graal.systems.system.WaitTask;
import graal.systems.system.domain.WorkflowTemplate;
import graal.systems.system.scheduler.planning.steps.StepCall;
import graal.systems.system.scheduler.planning.steps.StepExecutor;
import graal.systems.system.scheduler.planning.steps.StepResult;
import graal.systems.system.scheduler.planning.steps.WorkflowHttp;
import graal.systems.system.ErrorTask;
import graal.systems.system.Event;
import graal.systems.system.JobRun;
import graal.systems.system.JobTask;
import graal.systems.system.LogicalDate;
import graal.systems.system.RunningWorkflowRun;
import graal.systems.system.ScriptTask;
import graal.systems.system.Task;
import graal.systems.system.TimeTask;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.WorkflowRunStep;
import graal.systems.system.WorkflowTask;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.adapter.WorkflowRunStepRepositoryAdapter;
import graal.systems.system.domain.WorkflowCondition;
import graal.systems.system.domain.WorkflowDag;
import graal.systems.system.port.EventManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Le moteur des workflows, DANS graal-api et EN BASE (2026-10-10, registre F3.7/F3.9 ; ADR 0018).
 *
 * <p>Avant, l'exécution d'un run de workflow vivait dans la mémoire de la réplique qui l'avait accepté
 * ({@code InProcessWorkflowSchedulerAdapter}, R2.3) : un redémarrage ou un rollout le laissait
 * {@code running} pour toujours. Désormais un run accepté est seulement écrit {@code running} ; à chaque
 * tic ({@code graal.system.workflow-runner.poll}, 5 s), la réplique LEADER (même élection que le suivi
 * des runs) relit en base les runs en cours et leurs tentatives d'étape
 * ({@code s_system.workflow_run_step}), et fait avancer chacun :
 * <ol>
 *   <li>relit le statut des runs (de job, ou de sous-workflow) des étapes en cours, et termine leurs
 *   tentatives ; termine les attentes échues ;</li>
 *   <li>une tentative réservée dont le run n'a jamais été noté ({@code graal.system.workflow-runner.start-timeout},
 *   2 min) est perdue : graal-api est mort entre la réservation et le lancement. Elle compte comme un
 *   ÉCHEC (au plus une fois : jamais deux runs pour une tentative), donc la reprise s'applique ;</li>
 *   <li>une étape en échec est reprise tant qu'elle a des tentatives ({@code retries}, délai
 *   {@code retry_delay_seconds}) — chaque tentative est un nouveau run, qui reçoit
 *   {@code GRAAL_ATTEMPT} ;</li>
 *   <li>une étape en échec SANS tentative restante arrête la suite : plus rien n'est lancé, les étapes
 *   en cours vont à leur terme, puis le run finit {@code failed}. Tout réussi ou sauté :
 *   {@code complete} ; au-delà du délai ({@code graal.system.workflow-runner.timeout}, 24 h) :
 *   {@code failed} ;</li>
 *   <li>lance les étapes prêtes (toutes leurs dépendances réussies ou sautées), ou les saute
 *   ({@link WorkflowDag#skipped}).</li>
 * </ol>
 *
 * <p><b>Les types d'étape</b> (2026-10-19, voir {@link WorkflowDag}) : un {@link JobTask} et un
 * {@link ScriptTask} sont des runs de job (le second, d'un job bash géré, {@link WorkflowScriptJobs}) ;
 * un {@link WorkflowTask} est un run du workflow {@code ref}, créé {@code running} et avancé par ce même
 * moteur, son statut relu comme celui d'un run de job ({@code job_id} = le workflow, {@code job_run_id}
 * = son run, dans la ligne de l'étape) ; un {@link TimeTask} est une étape {@code running} sans run,
 * terminée au premier tic après son échéance ; une {@link ConditionTask} et une {@link ErrorTask} se
 * terminent à leur réservation.
 *
 * <p><b>Une seule exécution, à deux répliques.</b> Seul le leader tique ; et si deux répliques se
 * croyaient leader un instant, la clé primaire {@code (run, étape, tentative)} n'admet qu'une
 * réservation : seule celle qui l'a écrite lance le run. La fin du run est une écriture
 * conditionnelle ({@code where status = 'running'}) : une seule appelante émet l'événement de fin, donc
 * les alertes ({@code notifications.on_failure} / {@code on_success} du workflow, boîte du lanceur).
 *
 * <p><b>Droits.</b> Les étapes partent sous l'identité système, APRÈS le contrôle fait au lancement
 * sous l'autorisation du lanceur ({@code WorkflowManager#checkTasks}, récursif pour les
 * sous-workflows) ; avant chaque étape, le rattachement du job ou du sous-workflow au projet du run est
 * revérifié, et un sous-workflow ne se lance jamais s'il figure déjà dans la chaîne de ses parents
 * ({@value #META_CHAIN}) ou au-delà de {@link WorkflowDag#MAX_NESTING} niveaux.
 */
@Slf4j
@Service
public class WorkflowEngine implements SmartLifecycle {

    static final Set<String> SUCCESS = Set.of("complete", "completed", "succeeded");
    static final Set<String> FAILURE = Set.of("failed", "error", "killed", "cancelled", "canceled");
    /** La raison d'une étape sautée en aval d'un échec ({@code failure_policy=downstream}) : relue d'un tic à l'autre. */
    static final String BLOCKED_BY_FAILURE = "en aval d'une étape en échec : étape non lancée";

    /** Réveil du leader quand un run est accepté par une autre réplique : charge utile = l'id du run. */
    public static final String WAKE_CHANNEL = "graal_workflow_wake";
    /** Métadonnées posées sur le run de job d'une étape. */
    public static final String META_WORKFLOW_RUN = "graal.systems/workflow-run";
    /** Le workflow du run d'étape (2026-10-26) : dimension {@code workflow_id} de son usage facturé. */
    public static final String META_WORKFLOW = "graal.systems/workflow";
    public static final String META_STEP = "graal.systems/workflow-step";
    public static final String META_ATTEMPT = "graal.systems/attempt";
    /** Sur le run d'un sous-workflow : les workflows parents, du plus haut au plus proche, séparés par des virgules. */
    public static final String META_CHAIN = "graal.systems/workflow-chain";
    /** Sur le run d'un sous-workflow : le run de workflow parent. */
    public static final String META_PARENT_RUN = "graal.systems/parent-workflow-run";
    /** La clé des résultats d'un run de job ({@code GRAAL_RUN_RESULTS}, rangés par {@code EventManager}). */
    static final String RESULTS = "results";

    private final WorkflowRunStepRepositoryAdapter steps;
    private final WorkflowRepositoryAdapter workflows;
    private final TenantRegistryAdapter tenants;
    private final JobManagerInputPort jobManager;
    private final EventManagerInputPort events;
    private final LeaderElection leadership;
    private final ReplicaBus bus;
    private final InstantFactory instantFactory;
    private final WorkflowScriptJobs scriptJobs;
    private final boolean enabled;
    private final Duration poll;
    private final Duration timeout;
    private final Duration startTimeout;
    private final int batch;
    private final String issuers;
    /** ADR 0102 : les exécuteurs des étapes externes, et les appels en vol sur cette réplique. */
    private List<StepExecutor> executors = List.of();
    private boolean detachedCalls = true;
    private final Set<String> callsInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Appels en vol par locataire sur cette réplique : un locataire ne prend pas tout le pool d'appels. */
    private final Map<String, java.util.concurrent.atomic.AtomicInteger> callsPerTenant = new java.util.concurrent.ConcurrentHashMap<>();
    private int maxCallsPerTenant = 8;
    /**
     * Étapes en vol à la fois dans un run qui ne dit pas son {@code max_parallel_tasks} (décision du 2026-11-05) :
     * sans borne, un {@code for_each} de 500 éléments lançait 500 runs, refusés au-delà du quota du locataire, donc
     * des étapes en ÉCHEC au lieu d'une file. Un workflow peut demander plus, jusqu'à {@link WorkflowDag#MAX_PARALLEL_TASKS}.
     */
    private int defaultMaxParallelTasks = 16;
    /** L'état d'une étape externe : démarrage noté avant l'appel, puis démarrée ; l'élément d'un for_each. */
    static final String STATE_STARTING = "starting";
    static final String STATE_STARTED = "started";
    static final String STATE_ITEM = "item";
    static final String STATE_ITEM_INDEX = "item_index";
    static final String STATE_ITEMS = "items";
    private final Sinks.Many<String> wakes = Sinks.many().multicast().onBackpressureBuffer(256, false);
    private volatile Disposable loop;
    private volatile Disposable wakeListener;

    @Autowired
    public WorkflowEngine(WorkflowRunStepRepositoryAdapter steps, WorkflowRepositoryAdapter workflows,
                          TenantRegistryAdapter tenants, @Lazy JobManagerInputPort jobManager,
                          @Lazy EventManagerInputPort events, ObjectProvider<LeaderElection> leadership,
                          ObjectProvider<ReplicaBus> bus, InstantFactory instantFactory,
                          ObjectProvider<JobRepositoryAdapter> jobRepository,
                          ObjectProvider<graal.systems.system.adapter.InstanceTypeRepositoryAdapter> instanceTypes,
                          @Value("${graal.system.workflow-runner.enabled:true}") boolean enabled,
                          @Value("${graal.system.workflow-runner.poll:PT5S}") Duration poll,
                          @Value("${graal.system.workflow-runner.timeout:PT24H}") Duration timeout,
                          @Value("${graal.system.workflow-runner.start-timeout:PT2M}") Duration startTimeout,
                          @Value("${graal.system.workflow-runner.batch:50}") int batch,
                          @Value("${keycloak.issuers:}") String issuers) {
        this(steps, workflows, tenants, jobManager, events, leadership.getIfAvailable(() -> LeaderElection.ALWAYS),
                bus.getIfAvailable(LocalReplicaBus::new), instantFactory, jobRepository.getIfAvailable(), enabled, poll,
                timeout, startTimeout, batch, issuers);
        this.scriptJobs.useInstanceTypes(instanceTypes.getIfAvailable());
    }

    public WorkflowEngine(WorkflowRunStepRepositoryAdapter steps, WorkflowRepositoryAdapter workflows,
                          TenantRegistryAdapter tenants, JobManagerInputPort jobManager, EventManagerInputPort events,
                          LeaderElection leadership, ReplicaBus bus, InstantFactory instantFactory, boolean enabled,
                          Duration poll, Duration timeout, Duration startTimeout, int batch, String issuers) {
        this(steps, workflows, tenants, jobManager, events, leadership, bus, instantFactory, null, enabled, poll,
                timeout, startTimeout, batch, issuers);
    }

    public WorkflowEngine(WorkflowRunStepRepositoryAdapter steps, WorkflowRepositoryAdapter workflows,
                          TenantRegistryAdapter tenants, JobManagerInputPort jobManager, EventManagerInputPort events,
                          LeaderElection leadership, ReplicaBus bus, InstantFactory instantFactory,
                          JobRepositoryAdapter jobRepository, boolean enabled,
                          Duration poll, Duration timeout, Duration startTimeout, int batch, String issuers) {
        this.steps = steps;
        this.workflows = workflows;
        this.tenants = tenants;
        this.jobManager = jobManager;
        this.events = events;
        this.leadership = leadership;
        this.bus = bus;
        this.instantFactory = instantFactory;
        this.scriptJobs = new WorkflowScriptJobs(jobRepository);
        this.enabled = enabled;
        this.poll = poll;
        this.timeout = timeout;
        this.startTimeout = startTimeout;
        this.batch = batch;
        this.issuers = issuers;
    }

    @Autowired(required = false)
    public void setExecutors(List<StepExecutor> executors) {
        this.executors = executors == null ? List.of() : List.copyOf(executors);
    }

    @Autowired(required = false)
    public void setMaxCallsPerTenant(@Value("${graal.system.workflow-runner.calls-per-tenant:8}") int max) {
        this.maxCallsPerTenant = Math.max(1, max);
    }

    @Autowired(required = false)
    public void setDefaultMaxParallelTasks(@Value("${graal.system.workflow-runner.max-parallel-tasks-default:16}") int max) {
        this.defaultMaxParallelTasks = Math.clamp(max, 1, WorkflowDag.MAX_PARALLEL_TASKS);
    }

    /** Tests : les appels des étapes externes se font dans le tic, pas détachés. */
    public void setDetachedCalls(boolean detachedCalls) {
        this.detachedCalls = detachedCalls;
    }

    /** {@code graal.workflow.ticks} et {@code graal.workflow.steps} ; facultatif (tests construits à la main). */
    private MeterRegistry meterRegistry = GraalMeter.noop();

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    /** Le span {@code graal.trace.workflow.tick} ; facultatif. */
    private ObservationRegistry observationRegistry = ObservationRegistry.NOOP;

    @Autowired(required = false)
    public void setObservationRegistry(ObservationRegistry observationRegistry) {
        this.observationRegistry = observationRegistry;
    }

    private void countStep(String outcome) {
        GraalMeter.WORKFLOW_STEPS.counter(this.meterRegistry, outcome).increment();
    }

    /** Demande un tic rapide (un run vient d'être accepté) : localement, et au leader s'il est ailleurs. */
    public Mono<Void> wake(String workflowRunId) {
        this.wakes.tryEmitNext(workflowRunId);
        return this.bus.publish(WAKE_CHANNEL, workflowRunId).onErrorResume(e -> Mono.empty());
    }

    /** Un tic : fait avancer chaque run en cours. Rien si la réplique n'est pas leader. */
    public Mono<Void> tick(Instant now) {
        if (!this.leadership.isLeader()) {
            return Mono.empty();
        }
        AtomicReference<String> outcome = new AtomicReference<>("ok");
        return GraalObservations.observe(this.observationRegistry, GraalObservations.WORKFLOW_TICK, "workflow tick",
                KeyValues.empty(), KeyValues.empty(), null,
                observation -> observation.lowCardinalityKeyValue("outcome", outcome.get()),
                () -> Mono.<Void>defer(() -> {
            // Durée d'un tic du leader : `ok` même si un run y a échoué (il est journalisé et repris au tic
            // suivant) ; `error` si le tic lui-même n'a pas pu lire les runs en cours.
            Timer.Sample sample = Timer.start(this.meterRegistry);
            return this.steps.findRunning(this.batch)
                    .concatMap(running -> SystemAuthentications.runAsSystem(reconcile(running, now), running.tenantId(), this.issuers)
                            .onErrorResume(e -> {
                                log.warn("workflow run {} : tic en échec ({})", running.runId(), e.toString());
                                return Mono.empty();
                            }))
                    .then()
                    .doOnSuccess(v -> sample.stop(GraalMeter.WORKFLOW_TICKS.timer(this.meterRegistry, "ok")))
                    .doOnError(e -> {
                        outcome.set("error");
                        sample.stop(GraalMeter.WORKFLOW_TICKS.timer(this.meterRegistry, "error"));
                    });
        }));
    }

    Mono<Void> reconcile(RunningWorkflowRun running, Instant now) {
        return this.tenants.findTenantById(running.tenantId())
                // Optional d'abord : `advance` rend un Mono VIDE quand il n'y a rien à faire, qu'un
                // switchIfEmpty placé après lui prendrait pour un workflow disparu.
                .flatMap(tenant -> this.workflows.findWorkflowById(tenant, running.workflowId())
                        .map(Optional::of)
                        .defaultIfEmpty(Optional.empty())
                        .flatMap(found -> found.isEmpty()
                                ? finish(tenant, null, running, "failed", "workflow supprimé", now)
                                : this.workflows.findRunByWorkflowIdAndRunId(tenant, found.get().getId(), running.runId())
                                .flatMap(run -> this.steps.findSteps(running.runId()).collectList()
                                        .flatMap(list -> advance(tenant, found.get(), run, running, list, now)))));
    }

    private static Map<String, WorkflowRunStep> latest(List<WorkflowRunStep> all) {
        Map<String, WorkflowRunStep> latest = new HashMap<>();
        for (WorkflowRunStep step : all) {
            latest.merge(step.taskName(), step, (a, b) -> a.attempt() >= b.attempt() ? a : b);
        }
        return latest;
    }

    private Mono<Void> advance(Tenant tenant, Workflow workflow, WorkflowRun run, RunningWorkflowRun running,
                               List<WorkflowRunStep> all, Instant now) {
        WorkflowDag dag;
        try {
            dag = WorkflowDag.of(workflow);
        } catch (RuntimeException e) {
            return finish(tenant, workflow, running, "failed", "graphe invalide : " + e.getMessage(), now);
        }
        Map<String, WorkflowRunStep> latest = latest(all);
        // Premier tic d'un run : l'événement « started » (frise du run, boîte du lanceur, notifications.on_start).
        Mono<Void> started = all.isEmpty()
                ? event(tenant, new RunningWorkflowRun(tenant.getId(), workflow.getId(), run.getId(), null, null),
                "started", "Workflow started", null, "running", now)
                : Mono.empty();
        return started.thenMany(Flux.fromIterable(List.copyOf(latest.values())))
                .concatMap(step -> refresh(tenant, workflow, run, dag, step, latest, now).doOnNext(updated -> latest.put(updated.taskName(), updated)))
                .then(Mono.defer(() -> decide(tenant, workflow, run, running, dag, latest, now)));
    }

    /** Relit une tentative en cours ; rend la tentative à jour si elle vient de finir. */
    private Mono<WorkflowRunStep> refresh(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag, WorkflowRunStep step,
                                          Map<String, WorkflowRunStep> latest, Instant now) {
        if (WorkflowRunStep.STARTING.equals(step.status())) {
            if (step.updated() != null && step.updated().plus(this.startTimeout).isBefore(now)) {
                String error = "lost: no run recorded after its reservation";
                return this.steps.markFinished(step.workflowRunId(), step.taskName(), step.attempt(), WorkflowRunStep.FAILED, error, now)
                        .doOnSuccess(v -> countStep("failed"))
                        .thenReturn(with(step, WorkflowRunStep.FAILED, error, now));
            }
            return Mono.empty();
        }
        if (!WorkflowRunStep.RUNNING.equals(step.status())) {
            return Mono.empty();
        }
        Task task = dag.taskOf(step.taskName());
        if (task == null || isFanOutParent(task, step.taskName())) {
            return Mono.empty(); // une étape retirée, ou la ligne mère d'un for_each (avancée par fanOut)
        }
        if (task instanceof TimeTask time) {
            if (deadline(time, step).isAfter(now)) {
                return Mono.empty();
            }
            return finishStep(tenant, workflow, step, WorkflowRunStep.SUCCEEDED, null, null, now);
        }
        if (WorkflowDag.external(task)) {
            return refreshExternal(tenant, workflow, run, dag, task, step, latest, now);
        }
        if (step.jobId() == null || step.jobRunId() == null) {
            return Mono.empty();
        }
        // [statut, sorties] : les résultats publiés par un run de job deviennent les sorties de l'étape (ADR 0102).
        Mono<Object[]> observed = task instanceof WorkflowTask
                ? this.workflows.findRunByWorkflowIdAndRunId(tenant, step.jobId(), step.jobRunId())
                .filter(r -> r.getStatus() != null)
                .map(r -> new Object[]{r.getStatus(), Map.<String, Object>of("run_id", r.getId(), "status", r.getStatus())})
                : this.jobManager.findRunByJobIdAndRunId(tenant, step.jobId(), step.jobRunId())
                .filter(r -> r.getStatus() != null)
                .map(r -> new Object[]{r.getStatus(), resultsOf(r)});
        String what = task instanceof WorkflowTask ? "workflow run " : "job run ";
        return observed
                // Un run disparu (supprimé à la main) : l'étape échoue, elle ne reste pas en cours.
                .defaultIfEmpty(new Object[]{"failed", null})
                .flatMap(pair -> {
                    String s = String.valueOf(pair[0]).toLowerCase(Locale.ROOT);
                    String finished = SUCCESS.contains(s) ? WorkflowRunStep.SUCCEEDED
                            : FAILURE.contains(s) ? WorkflowRunStep.FAILED : null;
                    if (finished == null) {
                        return timedOut(task, step, now)
                                ? timeout(tenant, workflow, task, step, now)
                                : Mono.<WorkflowRunStep>empty();
                    }
                    @SuppressWarnings("unchecked")
                    Map<String, Object> outputs = pair[1] instanceof Map<?, ?> map && !map.isEmpty() ? (Map<String, Object>) map : null;
                    if (WorkflowRunStep.SUCCEEDED.equals(finished) && WorkflowDag.successCondition(task) != null) {
                        // Plus de délai de grâce (2026-11-26) : `prestop` posait « complete » sans résultats, l'événement
                        // `complete` les posait ~1 s après (mesuré sur dev le 2026-11-05). Désormais le statut terminal et
                        // les résultats sont écrits par la même mise à jour (EventManager#statusOf).
                        // 2026-11-05 : le run de job est complete, la TENTATIVE ne réussit que si sa condition tient.
                        return successConditionFailure(tenant, workflow, run, dag, task, step, outputs, latest)
                                .flatMap(failure -> finishStep(tenant, workflow, step,
                                        failure.isEmpty() ? WorkflowRunStep.SUCCEEDED : WorkflowRunStep.FAILED, failure.orElse(null), outputs, now));
                    }
                    return finishStep(tenant, workflow, step, finished, WorkflowRunStep.FAILED.equals(finished) ? what + s : null, outputs, now);
               })
                .onErrorResume(e -> {
                    log.warn("workflow run {} : statut de l'étape « {} » illisible ({})", step.workflowRunId(), step.taskName(), e.toString());
                    return Mono.empty();
                });
    }

    /**
     * La condition de réussite d'une étape job ou script (2026-11-05), quand son run de job a fini {@code complete} :
     * vide si elle tient, sinon la raison de l'échec de la TENTATIVE — fausse (« success_condition false:
     * results.rows = 0 »), ou non évaluable, dont un résultat lu ABSENT (« results.rows is absent »). Le run de job,
     * lui, reste {@code complete} : il a fait ce qu'on lui demandait, c'est l'étape du workflow qui refuse son résultat ;
     * les reprises ({@code retries}) s'appliquent comme à tout échec, chacune par un nouveau run.
     *
     * <p>Elle lit {@code results.<clé>} (alias {@code outputs}) : les résultats du run, caviardés comme les sorties
     * gardées de l'étape ({@link WorkflowHttp#redact}) — donc ce que liront les étapes aval — ; et les racines de toute
     * expression : étapes en amont, {@code params}, {@code run}, {@code item} d'un for_each…
     */
    @SuppressWarnings("unchecked")
    private Mono<java.util.Optional<String>> successConditionFailure(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag,
                                                                   Task task, WorkflowRunStep step, Map<String, Object> results,
                                                                   Map<String, WorkflowRunStep> latest) {
        WorkflowCondition condition;
        try {
            condition = WorkflowCondition.parse(WorkflowDag.successCondition(task));
        } catch (IllegalArgumentException e) {
            return Mono.just(java.util.Optional.of("success_condition invalid: " + e.getMessage()));
        }
        int index = WorkflowRunStep.itemIndex(step.taskName());
        WorkflowRunStep parent = index < 0 ? null : latest.get(WorkflowRunStep.baseName(step.taskName()));
        Object item = parent == null ? null : itemOf(parent, index);
        Map<String, Object> own = results == null ? Map.of() : (Map<String, Object>) WorkflowHttp.redact(results);
        return context(tenant, workflow, run, dag, task, condition.references(), item, index < 0 ? null : index, step.attempt(), latest)
                .map(base -> {
                    Map<String, Object> roots = new HashMap<>(base.roots());
                    roots.put("results", own);
                    roots.put("outputs", own);
                    WorkflowCondition.Context context = new WorkflowCondition.Context(base.steps(), roots, WorkflowCondition.OWN_RESULTS);
                    try {
                        if (condition.evaluate(context)) {
                            return java.util.Optional.<String>empty();
                        }
                        String reads = condition.describeReads(context, WorkflowCondition.OWN_RESULTS);
                        return java.util.Optional.of("success_condition false" + (reads.isEmpty() ? "" : ": " + reads));
                    } catch (IllegalArgumentException e) {
                        return java.util.Optional.of("success_condition not evaluable: " + e.getMessage());
                    }
                });
    }

    /** La ligne mère d'une étape à for_each (ses éléments sont les lignes {@code nom[i]}). */
    static boolean isFanOutParent(Task task, String stepName) {
        return task.getForEach() != null && task.getName().equals(stepName);
    }

    /** Vrai quand la tentative en cours d'une étape qui lance un run a dépassé son {@code timeout_seconds} (lot L2, 2026-10-21). */
    static boolean timedOut(Task task, WorkflowRunStep step, Instant now) {
        return task != null && WorkflowDag.launches(task) && task.getTimeoutSeconds() != null && step.created() != null
                && step.created().plusSeconds(task.getTimeoutSeconds()).isBefore(now);
    }

    /**
     * Le délai de l'étape est dépassé : son run (de job, ou de sous-workflow) est TUÉ — le même arrêt que celui
     * d'un run arrêté ou en dépassement de délai — et la tentative est marquée en échec avec la raison ; la
     * reprise ({@code retries}) s'applique ensuite comme à tout échec.
     */
    private Mono<WorkflowRunStep> timeout(Tenant tenant, Workflow workflow, Task task, WorkflowRunStep step, Instant now) {
        String error = "timeout: step exceeded " + task.getTimeoutSeconds() + " s (attempt " + step.attempt() + "), run killed";
        log.warn("workflow run {} : étape « {} » tentative {} : {}", step.workflowRunId(), step.taskName(), step.attempt(), error);
        Mono<Void> kill = task instanceof WorkflowTask
                ? killChild(tenant, step.jobId(), step.jobRunId())
                : kill(tenant, step.jobId(), step.jobRunId());
        return kill.then(Mono.defer(() -> finishStep(tenant, workflow, step, WorkflowRunStep.FAILED, error, null, now)));
    }

    private Mono<WorkflowRunStep> finishStep(Tenant tenant, Workflow workflow, WorkflowRunStep step, String finished, String error,
                                             Map<String, Object> outputs, Instant now) {
        @SuppressWarnings("unchecked")
        Map<String, Object> kept = outputs == null ? null : keep((Map<String, Object>) WorkflowHttp.redact(outputs));
        return this.steps.finish(step.workflowRunId(), step.taskName(), step.attempt(), finished, error, kept, null, now)
                .flatMap(won -> {
                    if (!won) {
                        return Mono.<WorkflowRunStep>empty();
                    }
                    countStep(WorkflowRunStep.SUCCEEDED.equals(finished) ? "succeeded" : WorkflowRunStep.SKIPPED.equals(finished) ? "skipped" : "failed");
                    return event(tenant, new RunningWorkflowRun(step.tenantId(), workflow.getId(), step.workflowRunId(), null, null),
                            "step", "Step " + step.taskName() + " (attempt " + step.attempt() + ") " + finished
                                    + (error == null ? "" : ": " + error), step, finished, now)
                            .thenReturn(step.finished(finished, error, kept, now));
                });
    }

    /** L'échéance d'une attente : sa date, ou le début de l'étape plus sa durée. */
    static Instant deadline(TimeTask task, WorkflowRunStep step) {
        if (task.getUntil() != null) {
            return task.getUntil();
        }
        int seconds = task.getDurationSeconds() == null ? 0 : Math.max(0, task.getDurationSeconds());
        return step.created().plusSeconds(seconds);
    }

    private static WorkflowRunStep with(WorkflowRunStep step, String status, String error, Instant now) {
        return step.finished(status, error, null, now);
    }

    // ---------------------------------------------------------------- étapes externes (ADR 0102)

    private StepExecutor executor(Task task) {
        for (StepExecutor executor : this.executors) {
            if (executor.supports(task)) {
                return executor;
            }
        }
        return null;
    }

    /** Une étape exécutée par graal-api : délai, puis appel si son interrogation est due et son bail libre. */
    private Mono<WorkflowRunStep> refreshExternal(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag, Task task,
                                                  WorkflowRunStep step, Map<String, WorkflowRunStep> latest, Instant now) {
        if (task.getTimeoutSeconds() != null && step.created() != null && step.created().plusSeconds(task.getTimeoutSeconds()).isBefore(now)) {
            return timeoutExternal(tenant, workflow, task, step, now);
        }
        boolean due = step.nextPollAt() != null && !step.nextPollAt().isAfter(now);
        boolean free = step.leaseUntil() == null || step.leaseUntil().isBefore(now);
        if (!due || !free) {
            return Mono.empty();
        }
        return dispatch(tenant, workflow, run, dag, task, step, latest, now);
    }

    /** Le délai d'une étape externe : une approbation suit {@code on_timeout}, un capteur {@code soft_fail}. */
    private Mono<WorkflowRunStep> timeoutExternal(Tenant tenant, Workflow workflow, Task task, WorkflowRunStep step, Instant now) {
        String after = task.getTimeoutSeconds() + " s";
        if (task instanceof ApprovalTask approval) {
            String onTimeout = approval.getOnTimeout() == null ? "fail" : approval.getOnTimeout();
            if ("approve".equals(onTimeout)) {
                Map<String, Object> outputs = new LinkedHashMap<>();
                outputs.put("approved", true);
                outputs.put("decided_by", "timeout");
                outputs.put("decided_at", now.toString());
                return finishStep(tenant, workflow, step, WorkflowRunStep.SUCCEEDED, null, outputs, now);
            }
            if ("skip".equals(onTimeout)) {
                return finishStep(tenant, workflow, step, WorkflowRunStep.SKIPPED, "timeout: no decision after " + after, null, now);
            }
            return finishStep(tenant, workflow, step, WorkflowRunStep.FAILED, "timeout: no decision after " + after, null, now);
        }
        if (task instanceof WaitTask wait) {
            return finishStep(tenant, workflow, step, Boolean.TRUE.equals(wait.getSoftFail()) ? WorkflowRunStep.SKIPPED : WorkflowRunStep.FAILED,
                    "timeout: condition not met after " + after, null, now);
        }
        return finishStep(tenant, workflow, step, WorkflowRunStep.FAILED, "timeout: step exceeded " + after + " (attempt " + step.attempt() + ")", null, now);
    }

    /**
     * Un appel d'une étape externe, sous son BAIL : seule l'appelante qui le prend appelle. Détaché du tic en
     * production (un appel lent ne retient pas les autres runs). Un démarrage noté {@code starting} sans résultat
     * (graal-api arrêté pendant l'appel) fait échouer la tentative : au plus une fois, la reprise s'applique.
     */
    private Mono<WorkflowRunStep> dispatch(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag, Task task,
                                           WorkflowRunStep step, Map<String, WorkflowRunStep> latest, Instant now) {
        StepExecutor executor = executor(task);
        if (executor == null) {
            return finishStep(tenant, workflow, step, WorkflowRunStep.FAILED, "feature_disabled: no executor for this step type", null, now);
        }
        Duration callTimeout = executor.callTimeout(task);
        String key = step.workflowRunId() + "/" + step.taskName() + "/" + step.attempt();
        java.util.concurrent.atomic.AtomicInteger tenantCalls = this.callsPerTenant.computeIfAbsent(tenant.getId(), t -> new java.util.concurrent.atomic.AtomicInteger());
        if (tenantCalls.incrementAndGet() > this.maxCallsPerTenant) {
            tenantCalls.decrementAndGet();
            return Mono.empty(); // au tic suivant : le locataire a déjà ses appels en vol
        }
        if (!this.callsInFlight.add(key)) {
            tenantCalls.decrementAndGet();
            return Mono.empty();
        }
        Map<String, WorkflowRunStep> snapshot = new HashMap<>(latest);
        Mono<WorkflowRunStep> work = this.steps.claim(step.workflowRunId(), step.taskName(), step.attempt(), now, now.plus(callTimeout).plusSeconds(30))
                .flatMap(claimed -> {
                    if (!claimed) {
                        return Mono.<WorkflowRunStep>empty();
                    }
                    Map<String, Object> state = step.state() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(step.state());
                    boolean started = Boolean.TRUE.equals(state.get(STATE_STARTED));
                    if (!started && Boolean.TRUE.equals(state.get(STATE_STARTING))) {
                        return finishStep(tenant, workflow, step, WorkflowRunStep.FAILED,
                                "lost: graal-api stopped during the call, which may or may not have reached its destination", null, now);
                    }
                    Mono<Void> mark = Mono.empty();
                    if (!started) {
                        Map<String, Object> starting = new LinkedHashMap<>(state);
                        starting.put(STATE_STARTING, true);
                        mark = this.steps.saveState(step.workflowRunId(), step.taskName(), step.attempt(), starting);
                    }
                    Object item = state.get(STATE_ITEM);
                    Integer index = state.get(STATE_ITEM_INDEX) instanceof Number n ? n.intValue() : null;
                    return mark.then(context(tenant, workflow, run, dag, task, cited(task), item, index, step.attempt(), snapshot))
                            .flatMap(context -> {
                                StepCall call = new StepCall(tenant, workflow, run, task, step, state, context, now);
                                return Mono.defer(() -> started ? executor.poll(call) : executor.start(call));
                            })
                            .timeout(callTimeout)
                            .onErrorResume(e -> Mono.just(new StepResult.Failed(reason(e), null)))
                            .flatMap(result -> apply(tenant, workflow, task, step, state, result, this.instantFactory.now()));
                })
                .doFinally(signal -> {
                    this.callsInFlight.remove(key);
                    tenantCalls.decrementAndGet();
                });
        if (!this.detachedCalls) {
            return work;
        }
        SystemAuthentications.runAsSystem(work.then(), tenant.getId(), this.issuers)
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(null, e -> log.warn("workflow run {} : appel de l'étape « {} » en échec ({})", step.workflowRunId(), step.taskName(), e.toString()));
        return Mono.empty();
    }

    static String reason(Throwable e) {
        if (e instanceof java.util.concurrent.TimeoutException) {
            return "timeout: the call did not answer in time";
        }
        if (e instanceof java.net.ConnectException || e instanceof java.net.http.HttpConnectTimeoutException) {
            return "unreachable: " + e.getClass().getSimpleName();
        }
        if (e instanceof java.net.http.HttpTimeoutException) {
            return "timeout: the destination did not answer in time";
        }
        String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        return message.length() > 2000 ? message.substring(0, 2000) : message;
    }

    /** Ce qu'un appel a décidé : fin (réussite, échec, saut) ou attente, avec son état et sa prochaine interrogation. */
    private Mono<WorkflowRunStep> apply(Tenant tenant, Workflow workflow, Task task, WorkflowRunStep step, Map<String, Object> state,
                                        StepResult result, Instant now) {
        return switch (result) {
            case StepResult.Done done -> finishStep(tenant, workflow, step, WorkflowRunStep.SUCCEEDED, null, keep(done.outputs()), now);
            case StepResult.Failed failed -> finishStep(tenant, workflow, step, WorkflowRunStep.FAILED, failed.error(), keep(failed.outputs()), now);
            case StepResult.Skipped skipped -> finishStep(tenant, workflow, step, WorkflowRunStep.SKIPPED, skipped.why(), keep(skipped.outputs()), now);
            case StepResult.Pending pending -> {
                Map<String, Object> next = new LinkedHashMap<>(state);
                if (pending.state() != null) {
                    next.putAll(pending.state());
                }
                next.remove(STATE_STARTING);
                boolean first = !Boolean.TRUE.equals(state.get(STATE_STARTED));
                next.put(STATE_STARTED, true);
                Instant poll = pending.next() == null ? null : now.plus(pending.next());
                Mono<Void> notify = first && task instanceof ApprovalTask
                        ? event(tenant, new RunningWorkflowRun(step.tenantId(), workflow.getId(), step.workflowRunId(), null, null), "step",
                        "Approval required for step " + step.taskName() + (pending.progress() == null ? "" : " (" + pending.progress() + ")"),
                        step, WorkflowRunStep.RUNNING, now)
                        : Mono.empty();
                yield this.steps.progress(step.workflowRunId(), step.taskName(), step.attempt(), next, pending.progress(), poll, now)
                        .then(notify)
                        .then(Mono.<WorkflowRunStep>empty());
            }
        };
    }

    /** Les sorties gardées : 64 Kio au plus une fois en JSON, sinon leur début. */
    static Map<String, Object> keep(Map<String, Object> outputs) {
        if (outputs == null) {
            return null;
        }
        String json = WorkflowHttp.mapper().writeValueAsString(outputs);
        if (json.length() <= WorkflowHttp.MAX_KEPT) {
            return outputs;
        }
        return Map.of("truncated", true, "text", json.substring(0, WorkflowHttp.MAX_KEPT));
    }

    /** Les étapes que citent les gabarits et les expressions d'une étape. */
    static Set<String> cited(Task task) {
        Set<String> cited = new HashSet<>();
        for (String text : WorkflowDag.templates(task).values()) {
            if (WorkflowTemplate.isTemplate(text)) {
                cited.addAll(WorkflowTemplate.parse(text).references());
            }
        }
        for (String expression : WorkflowDag.responseExpressions(task).values()) {
            cited.addAll(WorkflowCondition.parse(expression).references());
        }
        String successCondition = WorkflowDag.successCondition(task);
        if (successCondition != null) {
            cited.addAll(WorkflowCondition.parse(successCondition).references());
        }
        if (task instanceof ConditionTask condition && condition.getExpression() != null) {
            cited.addAll(WorkflowCondition.parse(condition.getExpression()).references());
        }
        return cited;
    }

    /**
     * Ce que lisent les gabarits d'une étape (ADR 0102) : les étapes citées (statut, sorties, erreur), les paramètres du
     * run, le run, le workflow, la tentative, et l'élément d'un for_each. Les sorties d'une ligne d'avant l'ADR 0102 (sans
     * {@code outputs}) sont relues dans les résultats de son run de job.
     */
    Mono<WorkflowCondition.Context> context(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag, Task task,
                                            Set<String> cited, Object item, Integer index, int attempt,
                                            Map<String, WorkflowRunStep> latest) {
        Map<String, Object> roots = new HashMap<>();
        Map<String, Object> params = new LinkedHashMap<>();
        try {
            params.putAll(WorkflowDag.parameters(run.getParameters()));
        } catch (IllegalArgumentException e) {
            // des paramètres illisibles ont été refusés au lancement ; rien à lire
        }
        roots.put("params", params);
        Map<String, Object> runRoot = new HashMap<>();
        runRoot.put("id", run.getId());
        runRoot.put("name", run.getName());
        runRoot.put("logical_date", LogicalDate.of(run).orElse(null));
        roots.put("run", runRoot);
        Map<String, Object> workflowRoot = new HashMap<>();
        workflowRoot.put("id", workflow.getId());
        workflowRoot.put("name", workflow.getName());
        roots.put("workflow", workflowRoot);
        roots.put("attempt", java.math.BigDecimal.valueOf(attempt));
        if (index != null) {
            roots.put("item", item);
            roots.put("item_index", java.math.BigDecimal.valueOf(index));
        }
        return Flux.fromIterable(cited)
                .concatMap(name -> {
                    WorkflowRunStep step = latest.get(name);
                    if (step == null) {
                        return Mono.<Map.Entry<String, WorkflowCondition.Outcome>>empty();
                    }
                    Task source = dag.task(name);
                    boolean hasRun = (source instanceof JobTask || source instanceof ScriptTask) && step.outputs() == null
                            && WorkflowRunStep.SUCCEEDED.equals(step.status()) && step.jobId() != null && step.jobRunId() != null;
                    Mono<Map<String, Object>> outputs = hasRun
                            ? this.jobManager.findRunByJobIdAndRunId(tenant, step.jobId(), step.jobRunId())
                            .map(WorkflowEngine::resultsOf)
                            .defaultIfEmpty(Map.of())
                            : Mono.just(step.outputs() == null ? Map.of() : step.outputs());
                    return outputs.map(o -> Map.entry(name, new WorkflowCondition.Outcome(step.status(), o, step.error())));
                })
                .collectMap(Map.Entry::getKey, Map.Entry::getValue)
                .map(steps -> new WorkflowCondition.Context(steps, roots));
    }

    /** L'élément {@code index} d'une ligne mère de for_each. */
    static Object itemOf(WorkflowRunStep parent, int index) {
        Object items = parent.state() == null ? null : parent.state().get(STATE_ITEMS);
        return items instanceof List<?> list && index < list.size() ? list.get(index) : null;
    }

    // ---------------------------------------------------------------- décision

    /** Ce qu'un tic permet encore de lancer : le plafond {@code max_parallel_tasks} et les verrous nommés. */
    static final class Plan {
        final List<Mono<Void>> starts = new ArrayList<>();
        int budget;
        final Map<String, Long> locks;
        final Set<String> taken = new HashSet<>();
        boolean deferred;
        boolean waitingRetry;

        Plan(int budget, Map<String, Long> locks) {
            this.budget = budget;
            this.locks = locks;
        }

        /** Vrai si une tentative de cette étape peut partir maintenant ; elle consomme alors une place et son verrou. */
        boolean admit(Task task) {
            if (this.budget <= 0) {
                this.deferred = true;
                return false;
            }
            String lock = task.getLock();
            if (lock != null && (this.locks.getOrDefault(lock, 0L) > 0 || this.taken.contains(lock))) {
                this.deferred = true;
                return false;
            }
            this.budget--;
            if (lock != null) {
                this.taken.add(lock);
            }
            return true;
        }
    }

    private Mono<Void> decide(Tenant tenant, Workflow workflow, WorkflowRun run, RunningWorkflowRun running,
                              WorkflowDag dag, Map<String, WorkflowRunStep> latest, Instant now) {
        Set<String> locks = new HashSet<>();
        for (Task task : dag.tasks()) {
            if (task.getLock() != null) {
                locks.add(task.getLock());
            }
        }
        if (locks.isEmpty() || run.getProjectId() == null) {
            return decide(tenant, workflow, run, running, dag, latest, now, Map.of());
        }
        return Flux.fromIterable(locks)
                .concatMap(lock -> this.steps.countLockHolders(tenant.getId(), run.getProjectId(), lock).map(n -> Map.entry(lock, n)))
                .collectMap(Map.Entry::getKey, Map.Entry::getValue)
                .flatMap(held -> decide(tenant, workflow, run, running, dag, latest, now, held));
    }

    private Mono<Void> decide(Tenant tenant, Workflow workflow, WorkflowRun run, RunningWorkflowRun running,
                              WorkflowDag dag, Map<String, WorkflowRunStep> latest, Instant now, Map<String, Long> locks) {
        Set<String> succeeded = new HashSet<>();
        Set<String> skipped = new HashSet<>();
        Set<String> inFlight = new HashSet<>();
        List<String> exhausted = new ArrayList<>();
        Set<String> failed = new HashSet<>();
        // failure_policy=downstream : les étapes sautées PARCE QU'un amont a échoué (elles bloquent leur propre aval).
        Set<String> blocked = new HashSet<>();
        boolean downstream = graal.systems.system.Workflow.FAILURE_POLICY_DOWNSTREAM.equals(workflow.getFailurePolicy());
        List<WorkflowRunStep> toRetry = new ArrayList<>();
        List<WorkflowRunStep> fanOuts = new ArrayList<>();
        int leaves = 0;
        for (WorkflowRunStep step : latest.values()) {
            Task owner = dag.taskOf(step.taskName());
            boolean active = WorkflowRunStep.RUNNING.equals(step.status()) || WorkflowRunStep.STARTING.equals(step.status());
            if (owner != null && active && !isFanOutParent(owner, step.taskName())) {
                leaves++;
            }
        }
        int max = workflow.getMaxParallelTasks() == null ? this.defaultMaxParallelTasks : workflow.getMaxParallelTasks();
        Plan plan = new Plan(Math.max(0, max - leaves), locks);
        for (WorkflowRunStep step : latest.values()) {
            Task task = dag.task(step.taskName());
            if (task == null) {
                continue; // une étape retirée du workflow depuis, ou un élément de for_each (avancé par sa ligne mère)
            }
            switch (step.status()) {
                case WorkflowRunStep.SUCCEEDED -> succeeded.add(step.taskName());
                case WorkflowRunStep.SKIPPED -> {
                    skipped.add(step.taskName());
                    if (BLOCKED_BY_FAILURE.equals(step.error())) {
                        blocked.add(step.taskName());
                    }
                }
                case WorkflowRunStep.FAILED -> {
                    if (task.getForEach() != null || step.attempt() >= WorkflowDag.maxAttempts(task)) {
                        failed.add(step.taskName());
                        // Le message d'une ErrorTask, d'une condition, d'une étape externe ou d'un for_each est la raison du run.
                        exhausted.add(step.error() != null && (task instanceof ErrorTask || task instanceof ConditionTask
                                || WorkflowDag.external(task) || task.getForEach() != null)
                                ? step.taskName() + " (" + step.error() + ")" : step.taskName());
                    } else if (step.updated() == null || !step.updated().plus(WorkflowDag.retryDelay(task)).isAfter(now)) {
                        toRetry.add(step);
                    } else {
                        plan.waitingRetry = true;
                    }
                }
                default -> {
                    inFlight.add(step.taskName());
                    if (isFanOutParent(task, step.taskName()) && WorkflowRunStep.RUNNING.equals(step.status())) {
                        fanOuts.add(step);
                    }
                }
            }
        }
        // Sans aucune règle de déclenchement dans le graphe, un échec définitif arrête la SUITE (le comportement
        // d'avant le lot L2) : rien de nouveau ; on attend la fin des étapes en cours.
        if (!exhausted.isEmpty() && !dag.usesTriggerRules() && !downstream) {
            return inFlight.isEmpty()
                    ? finish(tenant, workflow, running, "failed", "étape(s) en échec : " + String.join(", ", exhausted), now)
                    : Flux.fromIterable(fanOuts).concatMap(parent -> fanOut(tenant, workflow, run, dag, parent, latest, now, plan, true)).then();
        }
        Set<String> done = new HashSet<>(succeeded);
        done.addAll(skipped);
        if (exhausted.isEmpty() && dag.complete(done)) {
            return finish(tenant, workflow, running, "complete", null, now);
        }
        Instant created = running.created() == null ? run.getCreated() : running.created();
        if (created != null && created.plus(this.timeout).isBefore(now)) {
            return killInFlight(tenant, dag, latest.values())
                    .then(finish(tenant, workflow, running, "failed", "délai de " + this.timeout + " dépassé", now));
        }
        for (WorkflowRunStep parent : fanOuts) {
            plan.starts.add(fanOut(tenant, workflow, run, dag, parent, latest, now, plan, false));
        }
        for (WorkflowRunStep step : toRetry) {
            Task task = dag.task(step.taskName());
            if (plan.admit(task)) {
                plan.starts.add(launch(tenant, workflow, run, dag, task, step.attempt() + 1, latest, now));
            } else {
                plan.waitingRetry = true;
            }
        }
        // Lot L2 (2026-10-21), règles de déclenchement. Une étape `all_success` n'est plus lancée dès qu'une étape
        // a échoué définitivement (elle est sautée) ; `all_done` et `one_failed` le sont, une fois leurs dépendances
        // terminées. La fermeture est calculée en mémoire : une étape sautée termine ses dépendantes dans le même tic.
        boolean failing = !failed.isEmpty();
        Set<String> started = new HashSet<>(latest.keySet());
        Set<String> settled = new HashSet<>(done);
        Set<String> skippedNow = new HashSet<>(skipped);
        boolean progressed;
        do {
            progressed = false;
            for (Task task : dag.ready(settled, failed, started)) {
                boolean allSuccess = WorkflowDag.rule(task) == WorkflowDag.TriggerRule.ALL_SUCCESS;
                // stop (défaut) : un échec n'importe où arrête toute étape all_success. downstream : seulement celles
                // dont une dépendance directe a échoué, ou a été sautée pour cette raison (l'aval de l'échec).
                boolean halted = downstream
                        ? allSuccess && WorkflowDag.dependsOf(task).stream().anyMatch(d -> failed.contains(d) || blocked.contains(d))
                        : failing && allSuccess;
                if (halted || dag.skipped(task, skippedNow, failed)) {
                    started.add(task.getName());
                    plan.starts.add(skip(tenant, run, task, halted ? (downstream ? BLOCKED_BY_FAILURE : "run en échec : étape non lancée") : null, now));
                    if (halted && downstream) {
                        blocked.add(task.getName());
                    }
                    skippedNow.add(task.getName());
                    settled.add(task.getName());
                    progressed = true;
                } else if (task.getForEach() != null) {
                    // La ligne mère ne consomme pas de place : ses éléments, eux, en consomment.
                    started.add(task.getName());
                    plan.starts.add(launch(tenant, workflow, run, dag, task, 1, latest, now));
                } else if (plan.admit(task)) {
                    started.add(task.getName());
                    plan.starts.add(launch(tenant, workflow, run, dag, task, 1, latest, now));
                }
            }
        } while (progressed);
        if (plan.starts.isEmpty() && inFlight.isEmpty() && !plan.waitingRetry && !plan.deferred) {
            // Rien en cours, rien à lancer, rien à reprendre. Une étape en échec : le run est en échec, même si
            // une étape all_done a réussi ensuite. Sinon, graphe bloqué.
            return exhausted.isEmpty()
                    ? finish(tenant, workflow, running, "failed", "aucune étape ne peut plus démarrer", now)
                    : finish(tenant, workflow, running, "failed", "étape(s) en échec : " + String.join(", ", exhausted), now);
        }
        return Flux.concat(plan.starts).then();
    }

    /**
     * Fait avancer un for_each (ADR 0102) : relit ses éléments ({@code nom[i]}), relance ceux qui ont des reprises,
     * lance les suivants dans la limite de {@code max_parallel}, du plafond du run et du verrou ; termine la ligne mère
     * quand tout est fini — en échec dès qu'un élément a épuisé ses tentatives (plus rien de nouveau n'est lancé).
     *
     * @param draining le run s'arrête : ne rien lancer, terminer la ligne mère quand ses éléments sont finis
     */
    private Mono<Void> fanOut(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag, WorkflowRunStep parent,
                              Map<String, WorkflowRunStep> latest, Instant now, Plan plan, boolean draining) {
        Task task = dag.task(parent.taskName());
        Object raw = parent.state() == null ? null : parent.state().get(STATE_ITEMS);
        if (!(raw instanceof List<?> items)) {
            return finishStep(tenant, workflow, parent, WorkflowRunStep.FAILED, "for_each: items lost", null, now).then();
        }
        int maxParallel = task.getMaxParallel() == null ? WorkflowDag.DEFAULT_MAX_PARALLEL : task.getMaxParallel();
        int active = 0;
        int done = 0;
        List<String> failedItems = new ArrayList<>();
        List<WorkflowRunStep> retries = new ArrayList<>();
        List<Integer> pending = new ArrayList<>();
        List<Object> outputs = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            WorkflowRunStep item = latest.get(WorkflowRunStep.itemName(task.getName(), i));
            outputs.add(item == null || item.outputs() == null ? null : item.outputs());
            if (item == null) {
                pending.add(i);
                continue;
            }
            switch (item.status()) {
                case WorkflowRunStep.SUCCEEDED, WorkflowRunStep.SKIPPED -> done++;
                case WorkflowRunStep.FAILED -> {
                    if (item.attempt() >= WorkflowDag.maxAttempts(task)) {
                        failedItems.add(item.taskName());
                    } else if (item.updated() == null || !item.updated().plus(WorkflowDag.retryDelay(task)).isAfter(now)) {
                        retries.add(item);
                    } else {
                        active++; // en attente de reprise : occupe sa place
                        plan.waitingRetry = true;
                    }
                }
                default -> active++;
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("count", items.size());
        result.put("items", outputs);
        if (!failedItems.isEmpty() || draining) {
            // Plus rien de nouveau : on attend les éléments en vol, puis la ligne mère échoue.
            if (active > 0) {
                return Mono.empty();
            }
            if (!failedItems.isEmpty()) {
                return finishStep(tenant, workflow, parent, WorkflowRunStep.FAILED, "for_each: " + failedItems.size() + "/" + items.size()
                        + " item(s) failed: " + String.join(", ", failedItems.subList(0, Math.min(10, failedItems.size()))), keep(result), now).then();
            }
            if (done < items.size()) {
                return finishStep(tenant, workflow, parent, WorkflowRunStep.FAILED, "for_each: stopped with its run", keep(result), now).then();
            }
        }
        if (done == items.size()) {
            return finishStep(tenant, workflow, parent, WorkflowRunStep.SUCCEEDED, null, keep(result), now).then();
        }
        List<Mono<Void>> starts = new ArrayList<>();
        for (WorkflowRunStep retry : retries) {
            if (active >= maxParallel || !plan.admit(task)) {
                plan.waitingRetry = true;
                break;
            }
            int index = WorkflowRunStep.itemIndex(retry.taskName());
            starts.add(launchInstance(tenant, workflow, run, dag, new Instance(task, retry.taskName(), items.get(index), index),
                    retry.attempt() + 1, latest, now));
            active++;
        }
        for (int index : pending) {
            if (active >= maxParallel || !plan.admit(task)) {
                break;
            }
            starts.add(launchInstance(tenant, workflow, run, dag, new Instance(task, WorkflowRunStep.itemName(task.getName(), index),
                    items.get(index), index), 1, latest, now));
            active++;
        }
        return Flux.concat(starts).then();
    }

    private Mono<Void> skip(Tenant tenant, WorkflowRun run, Task task, String why, Instant now) {
        return reserveFinished(tenant, run, task.getName(), 1, WorkflowRunStep.SKIPPED, why, null, now);
    }

    /** Une tentative terminée dès sa réservation (jalon, condition, erreur, saut). */
    private Mono<Void> reserveFinished(Tenant tenant, WorkflowRun run, String name, int attempt, String status, String error,
                                       Map<String, Object> outputs, Instant now) {
        return this.steps.reserve(new WorkflowRunStep(run.getId(), tenant.getId(), name, attempt, null, null,
                status, error, now, now, outputs, null, null, null, null, null)).then();
    }

    /** Une étape, ou un élément {@code nom[i]} d'un for_each avec son élément. */
    record Instance(Task task, String name, Object item, Integer index) {
        static Instance of(Task task) {
            return new Instance(task, task.getName(), null, null);
        }
    }

    /** Lance UNE tentative d'étape, si cette appelante en obtient la réservation. */
    Mono<Void> launch(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag, Task task, int attempt,
                      Map<String, WorkflowRunStep> latest, Instant now) {
        if (task.getForEach() != null) {
            return launchFanOut(tenant, workflow, run, dag, task, latest, now);
        }
        return launchInstance(tenant, workflow, run, dag, Instance.of(task), attempt, latest, now);
    }

    /** La ligne mère d'un for_each : la liste rendue, gardée dans son état ; ses éléments partent aux tics suivants. */
    private Mono<Void> launchFanOut(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag, Task task,
                                    Map<String, WorkflowRunStep> latest, Instant now) {
        String text = task.getForEach().strip();
        Mono<Object> value = WorkflowTemplate.isTemplate(text)
                ? context(tenant, workflow, run, dag, task, WorkflowTemplate.parse(text).references(), null, null, 1, latest)
                .map(ctx -> {
                    Object rendered = WorkflowTemplate.parse(text).value(ctx);
                    return rendered instanceof String s && !s.isBlank() ? java.util.Optional.ofNullable(WorkflowDag.literalArray(s)).orElse(s) : rendered;
                })
                : Mono.justOrEmpty(WorkflowDag.literalArray(text));
        return value.map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
                .onErrorResume(IllegalArgumentException.class, e -> Mono.just(java.util.Optional.of(new IllegalArgumentException(e.getMessage()))))
                .flatMap(found -> {
                    Object items = found.orElse(null);
                    if (items instanceof IllegalArgumentException e) {
                        return reserveFinished(tenant, run, task.getName(), 1, WorkflowRunStep.FAILED, "for_each: " + e.getMessage(), null, now);
                    }
                    if (!(items instanceof List<?> list)) {
                        return reserveFinished(tenant, run, task.getName(), 1, WorkflowRunStep.FAILED, "for_each did not render a JSON array", null, now);
                    }
                    if (list.size() > WorkflowDag.MAX_ITEMS) {
                        return reserveFinished(tenant, run, task.getName(), 1, WorkflowRunStep.FAILED,
                                "for_each rendered " + list.size() + " items (at most " + WorkflowDag.MAX_ITEMS + ")", null, now);
                    }
                    if (list.isEmpty()) {
                        return reserveFinished(tenant, run, task.getName(), 1, WorkflowRunStep.SUCCEEDED, null,
                                Map.of("count", 0, "items", List.of()), now);
                    }
                    Map<String, Object> state = new LinkedHashMap<>();
                    state.put(STATE_ITEMS, list);
                    return this.steps.reserve(new WorkflowRunStep(run.getId(), tenant.getId(), task.getName(), 1, null, null,
                                    WorkflowRunStep.RUNNING, null, now, now, null, list.size() + " item(s)", state, null, null, null))
                            .filter(Boolean::booleanValue)
                            .flatMap(reserved -> this.wake(run.getId()))
                            .then();
                });
    }

    /** Lance une étape, ou un élément d'un for_each. */
    private Mono<Void> launchInstance(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag, Instance instance,
                                      int attempt, Map<String, WorkflowRunStep> latest, Instant now) {
        Task task = instance.task();
        if (WorkflowDag.external(task)) {
            return launchExternal(tenant, workflow, run, dag, instance, attempt, latest, now);
        }
        return switch (task) {
            case JobTask job -> renderParameters(tenant, workflow, run, dag, instance, attempt, latest)
                    .flatMap(parameters -> launchJob(tenant, workflow, run, instance, job.getRef(), attempt, Mono.empty(), parameters, now))
                    .onErrorResume(IllegalArgumentException.class, e -> reserveFinished(tenant, run, instance.name(), attempt,
                            WorkflowRunStep.FAILED, "template: " + e.getMessage(), null, now));
            case ScriptTask script -> {
                String jobId = WorkflowScriptJobs.jobId(tenant.getId(), workflow.getId(), task.getName());
                yield renderParameters(tenant, workflow, run, dag, instance, attempt, latest)
                        .flatMap(parameters -> launchJob(tenant, workflow, run, instance, jobId, attempt,
                                this.scriptJobs.upsert(tenant, workflow, script, this.instantFactory.now()).then(), parameters, now))
                        .onErrorResume(IllegalArgumentException.class, e -> reserveFinished(tenant, run, instance.name(), attempt,
                                WorkflowRunStep.FAILED, "template: " + e.getMessage(), null, now));
            }
            case WorkflowTask sub -> renderParameters(tenant, workflow, run, dag, instance, attempt, latest)
                    .flatMap(parameters -> launchWorkflow(tenant, workflow, run, sub, instance, attempt, parameters, now))
                    .onErrorResume(IllegalArgumentException.class, e -> reserveFinished(tenant, run, instance.name(), attempt,
                            WorkflowRunStep.FAILED, "template: " + e.getMessage(), null, now));
            case TimeTask time -> {
                WorkflowRunStep waiting = new WorkflowRunStep(run.getId(), tenant.getId(), instance.name(), attempt, null, null,
                        WorkflowRunStep.RUNNING, null, now, now);
                // Une échéance déjà passée (until dans le passé, durée nulle) : l'étape réussit aussitôt.
                yield deadline(time, waiting).isAfter(now)
                        ? this.steps.reserve(waiting).then()
                        : reserveFinished(tenant, run, instance.name(), attempt, WorkflowRunStep.SUCCEEDED, null, null, now);
            }
            case ConditionTask condition -> evaluate(tenant, workflow, run, dag, condition, latest)
                    .flatMap(result -> reserveFinished(tenant, run, instance.name(), attempt,
                            result ? WorkflowRunStep.SUCCEEDED : WorkflowRunStep.SKIPPED, null, Map.of("value", result), now))
                    .onErrorResume(e -> reserveFinished(tenant, run, instance.name(), attempt, WorkflowRunStep.FAILED,
                            "condition : " + e.getMessage(), null, now));
            case ErrorTask error -> reserveFinished(tenant, run, instance.name(), attempt, WorkflowRunStep.FAILED,
                    error.getMessage() == null || error.getMessage().isBlank() ? "error step " + task.getName() : error.getMessage(), null, now);
            // Un jalon (début, fin) réussit sans rien lancer.
            default -> reserveFinished(tenant, run, instance.name(), attempt, WorkflowRunStep.SUCCEEDED, null, null, now);
        };
    }

    /** Les paramètres d'une étape (job, script, sous-workflow), rendus : {@code nom=valeur} dans l'ordre. */
    private Mono<Map<String, String>> renderParameters(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag,
                                                       Instance instance, int attempt, Map<String, WorkflowRunStep> latest) {
        List<String> declared = WorkflowDag.stepParameters(instance.task());
        if (declared == null || declared.isEmpty()) {
            return Mono.just(Map.of());
        }
        return context(tenant, workflow, run, dag, instance.task(), cited(instance.task()), instance.item(), instance.index(), attempt, latest)
                .map(ctx -> {
                    Map<String, String> rendered = new LinkedHashMap<>();
                    WorkflowDag.parameters(declared).forEach((name, value) -> rendered.put(name,
                            WorkflowTemplate.isTemplate(value) ? WorkflowTemplate.parse(value).render(ctx) : value));
                    WorkflowDag.parametersJson(rendered); // borne, comme au lancement
                    return rendered;
                });
    }

    /** Une étape exécutée par graal-api (ADR 0102) : réservée en cours, son premier appel part aussitôt. */
    private Mono<Void> launchExternal(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag, Instance instance, int attempt,
                                      Map<String, WorkflowRunStep> latest, Instant now) {
        Map<String, Object> state = new LinkedHashMap<>();
        if (instance.index() != null) {
            state.put(STATE_ITEM, instance.item());
            state.put(STATE_ITEM_INDEX, instance.index());
        }
        WorkflowRunStep row = new WorkflowRunStep(run.getId(), tenant.getId(), instance.name(), attempt, null, null,
                WorkflowRunStep.RUNNING, null, now, now, null, null, state, now, null, instance.task().getLock());
        return this.steps.reserve(row)
                .filter(Boolean::booleanValue)
                .flatMap(reserved -> {
                    countStep("launched");
                    return event(tenant, new RunningWorkflowRun(tenant.getId(), workflow.getId(), run.getId(), null, null), "step",
                            "Step " + instance.name() + " (attempt " + attempt + ") started", row, WorkflowRunStep.RUNNING, now)
                            .then(dispatch(tenant, workflow, run, dag, instance.task(), row, latest, now).then());
                });
    }

    /** Évalue une condition sur les étapes qu'elle cite (statut, sorties, erreur) et les autres racines. */
    private Mono<Boolean> evaluate(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowDag dag, ConditionTask task,
                                   Map<String, WorkflowRunStep> latest) {
        WorkflowCondition condition = dag.condition(task.getName());
        return context(tenant, workflow, run, dag, task, condition.references(), null, null, 1, latest)
                .map(condition::evaluate);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> resultsOf(JobRun run) {
        Object results = run.getMetadata() == null || run.getMetadata().any() == null ? null : run.getMetadata().any().get(RESULTS);
        return results instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    /** Un run de job pour une tentative (JobTask, ScriptTask), après {@code prepare} (le job géré d'un script). */
    private Mono<Void> launchJob(Tenant tenant, Workflow workflow, WorkflowRun run, Instance instance, String jobId, int attempt,
                                 Mono<Void> prepare, Map<String, String> parameters, Instant now) {
        Task task = instance.task();
        WorkflowRunStep step = new WorkflowRunStep(run.getId(), tenant.getId(), instance.name(), attempt, jobId,
                null, WorkflowRunStep.STARTING, null, now, now, null, null, null, null, null, task.getLock());
        return this.steps.reserve(step)
                .filter(Boolean::booleanValue)
                .flatMap(reserved -> prepare
                        // defer : le job géré d'un script n'existe qu'APRÈS prepare.
                        .then(Mono.defer(() -> this.jobManager.findJobByJobId(tenant, jobId)))
                        // Dernier garde-fou avant un lancement en système : le job est toujours celui du projet
                        // du workflow. Les droits du lanceur ont été vérifiés au lancement (checkTasks).
                        .filter(job -> job.getProjectId() != null && job.getProjectId().equals(run.getProjectId()))
                        .switchIfEmpty(Mono.error(() -> new IllegalStateException("job " + jobId + " hors du projet " + run.getProjectId())))
                        .flatMap(job -> this.jobManager.createRunForJob(tenant, jobId, stepRun(run, task, instance.name(), attempt, parameters)))
                        .flatMap(created -> this.steps.markRunning(run.getId(), instance.name(), attempt, created.getId(), this.instantFactory.now())
                                .then(event(tenant, new RunningWorkflowRun(tenant.getId(), workflow.getId(), run.getId(), null, null), "step",
                                        "Step " + instance.name() + " (attempt " + attempt + ") started",
                                        new WorkflowRunStep(run.getId(), tenant.getId(), instance.name(), attempt, jobId,
                                                created.getId(), WorkflowRunStep.RUNNING, null, now, now), WorkflowRunStep.RUNNING, now))
                                .then(killIfStopped(tenant, run, jobId, created)))
                        .doOnSuccess(v -> {
                            log.info("workflow run {} : étape « {} » tentative {} lancée", run.getId(), instance.name(), attempt);
                            countStep("launched");
                        })
                        .onErrorResume(e -> failLaunch(run, instance.name(), attempt, e)))
               .then();
    }

    private Mono<Void> failLaunch(WorkflowRun run, String name, int attempt, Throwable e) {
        log.warn("workflow run {} : étape « {} » tentative {} non lancée : {}", run.getId(), name, attempt, e.toString());
        countStep("launch_failed");
        return this.steps.markFinished(run.getId(), name, attempt, WorkflowRunStep.FAILED,
                String.valueOf(e.getMessage()), this.instantFactory.now());
    }

    /** Les workflows parents d'un run (lus dans ses métadonnées), du plus haut au plus proche. */
    static List<String> chainOf(WorkflowRun run) {
        Object chain = run.getMetadata() == null || run.getMetadata().any() == null ? null : run.getMetadata().any().get(META_CHAIN);
        if (!(chain instanceof String text) || text.isBlank()) {
            return List.of();
        }
        return Arrays.stream(text.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /** Un run du workflow {@code ref} pour une tentative, créé {@code running} : ce moteur l'avance. */
    private Mono<Void> launchWorkflow(Tenant tenant, Workflow workflow, WorkflowRun run, WorkflowTask task, Instance instance, int attempt,
                                      Map<String, String> parameters, Instant now) {
        WorkflowRunStep step = new WorkflowRunStep(run.getId(), tenant.getId(), instance.name(), attempt, task.getRef(),
                null, WorkflowRunStep.STARTING, null, now, now, null, null, null, null, null, task.getLock());
        List<String> chain = new ArrayList<>(chainOf(run));
        chain.add(workflow.getId());
        return this.steps.reserve(step)
                .filter(Boolean::booleanValue)
                .flatMap(reserved -> this.workflows.findWorkflowById(tenant, task.getRef())
                        // Mêmes garde-fous qu'un job : le sous-workflow est du projet du run ; jamais un cycle,
                        // jamais plus profond que MAX_NESTING. Les droits du lanceur sont vérifiés au lancement.
                        .filter(sub -> sub.getProjectId() != null && sub.getProjectId().equals(run.getProjectId()))
                        .switchIfEmpty(Mono.error(() -> new IllegalStateException("workflow " + task.getRef() + " hors du projet " + run.getProjectId())))
                        .flatMap(sub -> {
                            if (chain.contains(sub.getId())) {
                                return Mono.error(new IllegalStateException("cycle : " + String.join(" -> ", chain) + " -> " + sub.getId()));
                            }
                            if (chain.size() > WorkflowDag.MAX_NESTING) {
                                return Mono.error(new IllegalStateException("sous-workflows imbriqués sur plus de " + WorkflowDag.MAX_NESTING + " niveaux"));
                            }
                            WorkflowDag.of(sub); // un graphe invalide échoue ici, pas dans le run enfant
                            WorkflowRun child = childRun(run, sub, task, instance.name(), attempt, chain, parameters, this.instantFactory.now());
                            // Les paramètres déclarés du sous-workflow : défauts posés, valeurs vérifiées (ADR 0102).
                            child.setParameters(graal.systems.system.domain.WorkflowInputs.apply(sub.getInputs(), child.getParameters()));
                            return this.workflows.createRunForWorkflow(tenant, sub, child);
                        })
                        .flatMap(child -> this.steps.markRunning(run.getId(), instance.name(), attempt, child.getId(), this.instantFactory.now())
                                .then(event(tenant, new RunningWorkflowRun(tenant.getId(), workflow.getId(), run.getId(), null, null), "step",
                                        "Step " + instance.name() + " (attempt " + attempt + ") started",
                                        new WorkflowRunStep(run.getId(), tenant.getId(), instance.name(), attempt, task.getRef(),
                                                child.getId(), WorkflowRunStep.RUNNING, null, now, now), WorkflowRunStep.RUNNING, now))
                                .then(this.wake(child.getId()))
                                .then(this.steps.runStatus(tenant.getId(), run.getId())
                                        .filter(status -> !"running".equals(status))
                                        .flatMap(status -> killChild(tenant, task.getRef(), child.getId()))))
                        .doOnSuccess(v -> log.info("workflow run {} : sous-workflow « {} » tentative {} lancé", run.getId(), instance.name(), attempt))
                        .onErrorResume(e -> failLaunch(run, instance.name(), attempt, e)))
                .then();
    }

    /** Le run d'un sous-workflow : même infrastructure, même lanceur, la chaîne de ses parents. */
    static WorkflowRun childRun(WorkflowRun parent, Workflow sub, Task task, int attempt, List<String> chain, Instant now) {
        return childRun(parent, sub, task, task.getName(), attempt, chain, Map.of(), now);
    }

    /** Le run d'un sous-workflow, ses paramètres = ceux du parent, ceux de l'étape l'emportant (ADR 0102). */
    static WorkflowRun childRun(WorkflowRun parent, Workflow sub, Task task, String name, int attempt, List<String> chain,
                                Map<String, String> parameters, Instant now) {
        WorkflowRun child = new WorkflowRun();
        child.setWorkflowId(sub.getId());
        child.setProjectId(sub.getProjectId());
        child.setName(parent.getName() + "/" + name + (attempt > 1 ? "#" + attempt : ""));
        child.setDescription("Étape « " + name + " » (tentative " + attempt + ") du run de workflow " + parent.getId());
        child.setInfrastructureId(parent.getInfrastructureId());
        child.setDeviceId(parent.getDeviceId());
        // Le lanceur du parent : c'est sous SON autorisation que le sous-workflow a été contrôlé (checkTasks),
        // et c'est lui que les notifications du sous-workflow préviennent.
        child.setOwner(parent.getOwner());
        child.setStatus("running");
        child.setCreated(now);
        child.setUpdated(now);
        if (parameters == null || parameters.isEmpty()) {
            child.setParameters(parent.getParameters());
        } else {
            Map<String, String> merged = new LinkedHashMap<>(WorkflowDag.parameters(parent.getParameters()));
            merged.putAll(parameters);
            List<String> list = new ArrayList<>();
            merged.forEach((k, v) -> list.add(k + "=" + v));
            child.setParameters(list);
        }
        Metadata metadata = new Metadata();
        LogicalDate.of(parent).ifPresent(date -> metadata.set(LogicalDate.KEY, date));
        if (parent.getMetadata() != null && parent.getMetadata().any() != null) {
            for (String key : new String[]{graal.systems.system.TriggerContext.TRIGGER_KEY, graal.systems.system.TriggerContext.EVENT_KEY}) {
                Object value = parent.getMetadata().any().get(key);
                if (value instanceof String text) {
                    metadata.set(key, text);
                }
            }
        }
        metadata.set(META_CHAIN, String.join(",", chain));
        metadata.set(META_PARENT_RUN, parent.getId());
        metadata.set(META_STEP, name);
        metadata.set(META_ATTEMPT, String.valueOf(attempt));
        child.setMetadata(metadata);
        return child;
    }

    /** Le run de job d'une tentative : nom, propriétaire système, date logique, tentative. */
    static JobRun stepRun(WorkflowRun run, Task task, int attempt) {
        Map<String, String> parameters = task instanceof JobTask job ? WorkflowDag.parameters(job.getParameters()) : Map.of();
        return stepRun(run, task, task.getName(), attempt, parameters);
    }

    /**
     * Le run de job d'une tentative (ADR 0102) : {@code name} est celui de l'étape ou de l'élément de for_each,
     * {@code parameters} ceux de l'étape déjà rendus ; la cible de l'étape remplace celle du run.
     */
    static JobRun stepRun(WorkflowRun run, Task task, String name, int attempt, Map<String, String> parameters) {
        JobRun jobRun = new JobRun();
        jobRun.setName(run.getName() + "/" + name + (attempt > 1 ? "#" + attempt : ""));
        jobRun.setDescription("Étape « " + name + " » (tentative " + attempt + ") du run de workflow " + run.getId());
        jobRun.setInfrastructureId(run.getInfrastructureId());
        jobRun.setDeviceId(run.getDeviceId());
        if (task.getInfrastructureId() != null && !task.getInfrastructureId().isBlank()) {
            jobRun.setInfrastructureId(task.getInfrastructureId());
            jobRun.setDeviceId(null);
        } else if (task.getDeviceId() != null && !task.getDeviceId().isBlank()) {
            jobRun.setDeviceId(task.getDeviceId());
            jobRun.setInfrastructureId(null);
        }
        jobRun.setOwner(SystemAuthentications.SUBJECT); // l'appelant lui-même (checkClientOwner), comme JobPlanner
        Metadata metadata = new Metadata();
        LogicalDate.of(run).ifPresent(date -> metadata.set(LogicalDate.KEY, date));
        // Un run de workflow lancé par un déclencheur transmet son événement à chaque étape.
        if (run.getMetadata() != null && run.getMetadata().any() != null) {
            for (String key : new String[]{graal.systems.system.TriggerContext.TRIGGER_KEY, graal.systems.system.TriggerContext.EVENT_KEY}) {
                Object value = run.getMetadata().any().get(key);
                if (value instanceof String text) {
                    metadata.set(key, text);
                }
            }
        }
        metadata.set(META_WORKFLOW_RUN, run.getId());
        if (run.getWorkflowId() != null) {
            metadata.set(META_WORKFLOW, run.getWorkflowId());
        }
        metadata.set(META_STEP, name);
        metadata.set(META_ATTEMPT, String.valueOf(attempt));
        // Lot L2 (2026-10-21) : les paramètres du run de workflow (et ceux de l'étape, que le lancement
        // l'emporte sur) arrivent au pod dans GRAAL_WORKFLOW_PARAMETERS, comme GRAAL_ATTEMPT : métadonnée du
        // run → modèle du gabarit → variable d'environnement (jamais un Secret).
        Map<String, String> merged = new LinkedHashMap<>();
        if (parameters != null) {
            merged.putAll(parameters);
        }
        merged.putAll(WorkflowDag.parameters(run.getParameters()));
        if (!merged.isEmpty()) {
            metadata.set(graal.systems.system.RunAttempt.PARAMETERS_KEY, WorkflowDag.parametersJson(merged));
        }
        jobRun.setMetadata(metadata);
        return jobRun;
    }

    /** Le run a pu être arrêté PENDANT le lancement : son étape tout juste créée est alors tuée. */
    private Mono<Void> killIfStopped(Tenant tenant, WorkflowRun run, String jobId, JobRun created) {
        return this.steps.runStatus(tenant.getId(), run.getId())
                .filter(status -> !"running".equals(status))
                .flatMap(status -> kill(tenant, jobId, created.getId()))
                .then();
    }

    /** Tue les runs (de job, de sous-workflow) des tentatives encore en cours d'un run de workflow (arrêt, délai). */
    public Mono<Void> killInFlight(Tenant tenant, WorkflowDag dag, Iterable<WorkflowRunStep> steps) {
        return Flux.fromIterable(steps)
                .filter(step -> WorkflowRunStep.RUNNING.equals(step.status()) || WorkflowRunStep.STARTING.equals(step.status()))
                .concatMap(step -> (step.jobId() == null || step.jobRunId() == null
                        // Une étape sans run (externe, attente, ligne mère de for_each) : rien à tuer, elle s'arrête.
                        ? Mono.<Void>empty()
                        : dag != null && dag.taskOf(step.taskName()) instanceof WorkflowTask
                        ? killChild(tenant, step.jobId(), step.jobRunId())
                        : kill(tenant, step.jobId(), step.jobRunId()))
                        // L'étape elle-même : le run de workflow est déjà terminé, aucun tic ne la relira — elle
                        // restait « running » sous un run « killed » (mesuré sur dev le 2026-10-27).
                        .then(this.steps.markFinished(step.workflowRunId(), step.taskName(), step.attempt(),
                                WorkflowRunStep.FAILED, "stopped with its workflow run", this.instantFactory.now())))
                .then();
    }

    /** Arrêt d'un run de workflow (PATCH status=killed, suppression) : ses étapes en cours sont tuées. */
    public Mono<Void> stop(Tenant tenant, String workflowRunId) {
        return stop(tenant, null, workflowRunId);
    }

    /** Arrêt d'un run du workflow {@code workflow} : ses étapes en cours sont tuées, sous-workflows compris. */
    public Mono<Void> stop(Tenant tenant, Workflow workflow, String workflowRunId) {
        WorkflowDag dag;
        try {
            dag = workflow == null ? null : WorkflowDag.of(workflow);
        } catch (RuntimeException e) {
            dag = null;
        }
        WorkflowDag known = dag;
        return SystemAuthentications.runAsSystem(this.steps.findSteps(workflowRunId).collectList()
                .flatMap(all -> killInFlight(tenant, known, latest(all).values())), tenant.getId(), this.issuers);
    }

    /** Arrête le run d'un sous-workflow, puis ses propres étapes en cours. */
    private Mono<Void> killChild(Tenant tenant, String workflowId, String workflowRunId) {
        return this.steps.finishRun(tenant.getId(), workflowRunId, "killed", this.instantFactory.now())
                .then(this.workflows.findWorkflowById(tenant, workflowId)
                        .map(Optional::of)
                        .defaultIfEmpty(Optional.empty()))
                .flatMap(sub -> stop(tenant, sub.orElse(null), workflowRunId))
                .onErrorResume(e -> {
                    log.warn("run de sous-workflow {}/{} non arrêté : {}", workflowId, workflowRunId, e.toString());
                    return Mono.empty();
                });
    }

    /** Suppression d'un workflow : les jobs gérés de ses étapes script partent avec lui. */
    public Mono<Void> forget(Tenant tenant, Workflow workflow) {
        return SystemAuthentications.runAsSystem(this.scriptJobs.forget(tenant, workflow), tenant.getId(), this.issuers);
    }

    private Mono<Void> kill(Tenant tenant, String jobId, String jobRunId) {
        return this.jobManager.findJobByJobId(tenant, jobId)
                .flatMap(job -> this.jobManager.findRunByJobIdAndRunId(tenant, jobId, jobRunId)
                        .filter(old -> old.getStatus() == null || !(SUCCESS.contains(old.getStatus().toLowerCase(Locale.ROOT))
                                || FAILURE.contains(old.getStatus().toLowerCase(Locale.ROOT))))
                        .flatMap(old -> {
                            JobRun next = copy(old);
                            next.setStatus("killed");
                            return this.jobManager.updateRun(tenant, job, old, next);
                        }))
                .then()
                .onErrorResume(e -> {
                    log.warn("run {}/{} non tué : {}", jobId, jobRunId, e.toString());
                    return Mono.empty();
                });
    }

    static JobRun copy(JobRun old) {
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

    /**
     * Termine le run (écriture conditionnelle) puis, si CETTE appelante l'a terminé, émet l'événement de
     * fin : c'est lui qui déclenche les alertes du workflow et la boîte de son lanceur.
     */
    private Mono<Void> finish(Tenant tenant, Workflow workflow, RunningWorkflowRun running, String status, String why, Instant now) {
        return this.steps.finishRun(tenant.getId(), running.runId(), status, now)
                .filter(Boolean::booleanValue)
                .flatMap(won -> {
                    log.info("workflow run {} : {}{}", running.runId(), status, why == null ? "" : " (" + why + ")");
                    if (workflow == null) {
                        return Mono.<Void>empty();
                    }
                    return event(tenant, new RunningWorkflowRun(tenant.getId(), workflow.getId(), running.runId(), null, null),
                            status, why == null ? "Workflow " + status : why, null, status, now);
                })
                .then();
    }

    /**
     * Un événement {@code workflowrun} : de fin (il fixe le statut et déclenche les alertes), ou
     * d'étape ({@code step} dans les métadonnées : ni statut ni alerte, la frise du run seulement).
     */
    private Mono<Void> event(Tenant tenant, RunningWorkflowRun running, String type, String message,
                             WorkflowRunStep step, String status, Instant at) {
        if (this.events == null) {
            return Mono.empty();
        }
        return Mono.justOrEmpty(running.workflowId()).flatMap(id -> {
                    Event event = new Event();
                    event.setTenantId(tenant.getId());
                    event.setObjectType("workflowrun");
                    event.setObjectId(running.runId());
                    event.setType(type);
                    event.setMessage(message);
                    event.setAt(at);
                    Metadata metadata = new Metadata();
                    metadata.set("workflow_id", id);
                    metadata.set("status", status);
                    if (step != null) {
                        metadata.set("step", step.taskName());
                        metadata.set("attempt", String.valueOf(step.attempt()));
                        if (step.jobRunId() != null) {
                            metadata.set("job_id", step.jobId());
                            metadata.set("job_run_id", step.jobRunId());
                        }
                    }
                    event.setMetadata(metadata);
                    return SystemAuthentications.runAsSystem(this.events.createEventForObjectTypeAndId(tenant, event), tenant.getId(), this.issuers);
                })
                .then()
                .onErrorResume(e -> {
                    log.warn("workflow run {} : événement {} non écrit ({})", running.runId(), type, e.toString());
                    return Mono.empty();
                });
    }

    @Override
    public void start() {
        if (!this.enabled) {
            log.info("moteur des workflows : coupé (graal.system.workflow-runner.enabled=false)");
            return;
        }
        log.info("moteur des workflows : tic toutes les {}, délai {}, {} run(s) au plus par tic", this.poll, this.timeout, this.batch);
        this.wakeListener = this.bus.listen(WAKE_CHANNEL)
                .retryWhen(Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(1)).maxBackoff(Duration.ofSeconds(30)))
                .subscribe(this.wakes::tryEmitNext);
        Flux<Object> ticks = Flux.merge(
                Flux.interval(this.poll, this.poll, Schedulers.boundedElastic()),
                this.wakes.asFlux().sample(Duration.ofMillis(500)));
        this.loop = ticks
                .onBackpressureDrop()
                .concatMap(t -> tick(this.instantFactory.now())
                        .onErrorResume(e -> {
                            log.error("moteur des workflows : tic en échec", e);
                            return Mono.empty();
                        }), 1)
                .subscribe();
    }

    @Override
    public void stop() {
        Disposable current = this.loop;
        if (current != null) {
            current.dispose();
            this.loop = null;
        }
        Disposable listener = this.wakeListener;
        if (listener != null) {
            listener.dispose();
            this.wakeListener = null;
        }
    }

    @Override
    public boolean isRunning() {
        return this.loop != null && !this.loop.isDisposed();
    }
}

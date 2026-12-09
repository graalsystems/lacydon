// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning;

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.system.AgentTask;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.LocalReplicaBus;
import graal.systems.system.ApprovalTask;
import graal.systems.system.Event;
import graal.systems.system.HttpTask;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.JobTask;
import graal.systems.system.RunningWorkflowRun;
import graal.systems.system.Task;
import graal.systems.system.WaitTask;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.WorkflowRunStep;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.port.EventManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.scheduler.planning.steps.ApprovalStepExecutor;
import graal.systems.system.scheduler.planning.steps.StepCall;
import graal.systems.system.scheduler.planning.steps.StepExecutor;
import graal.systems.system.scheduler.planning.steps.StepResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static graal.systems.system.domain.WorkflowDagTest.job;
import static graal.systems.system.domain.WorkflowDagTest.workflow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * ADR 0102 dans le moteur en base : sorties d'étape et gabarits, étapes externes (appel, attente, démarrage perdu,
 * délai), approbation, for_each, max_parallel_tasks, verrous nommés, cible par étape. Même banc que
 * {@link WorkflowEngineTaskTypesTest} ; un faux exécuteur pour les étapes http, appelé dans le tic.
 */
class WorkflowEngineStepsTest {

    private static final Instant T0 = Instant.parse("2026-10-19T08:00:00Z");

    private final AtomicReference<Instant> clock = new AtomicReference<>(T0);
    private final InMemoryWorkflowRunSteps store = new InMemoryWorkflowRunSteps();
    private final Tenant tenant = new Tenant();
    private JobManagerInputPort jobs;
    private JobRepositoryAdapter jobStore;
    private WorkflowRepositoryAdapter workflows;
    private TenantRegistryAdapter tenants;
    private EventManagerInputPort events;
    /** jobRunId → statut du run de job. */
    private final Map<String, String> statuts = new ConcurrentHashMap<>();
    /** jobRunId → résultats publiés par le run. */
    private final Map<String, Map<String, Object>> resultats = new ConcurrentHashMap<>();
    /** La dernière écriture de chaque run de job (`updated`) ; absente = ancienne, la condition est évaluée aussitôt. */
    private final Map<String, Instant> ecrits = new ConcurrentHashMap<>();
    private final List<JobRun> lances = new CopyOnWriteArrayList<>();
    private final List<Event> emis = new CopyOnWriteArrayList<>();
    /** Les jobs gérés écrits dans le magasin des jobs. */
    private final Map<String, Job> jobsGeres = new ConcurrentHashMap<>();
    private final Map<String, Workflow> wfs = new ConcurrentHashMap<>();
    /** Les runs de workflow, par id. */
    private final Map<String, WorkflowRun> runs = new ConcurrentHashMap<>();
    private final AtomicInteger sequence = new AtomicInteger();

    @BeforeEach
    void before() {
        this.tenant.setId("energie-demo");
        this.jobs = Mockito.mock(JobManagerInputPort.class);
        this.jobStore = Mockito.mock(JobRepositoryAdapter.class);
        this.workflows = Mockito.mock(WorkflowRepositoryAdapter.class);
        this.tenants = Mockito.mock(TenantRegistryAdapter.class);
        this.events = Mockito.mock(EventManagerInputPort.class);
        Mockito.when(this.tenants.findTenantById("energie-demo")).thenReturn(Mono.just(this.tenant));
        Mockito.when(this.jobs.createRunForJob(any(), anyString(), any())).thenAnswer(inv -> {
            JobRun created = inv.getArgument(2);
            created.setId(inv.<String>getArgument(1) + "-run-" + this.sequence.incrementAndGet());
            created.setJobId(inv.getArgument(1));
            created.setStatus("running");
            this.lances.add(created);
            return Mono.just(created);
        });
        // Les jobs du projet ; un job géré n'existe que s'il a été écrit dans le magasin.
        Mockito.when(this.jobs.findJobByJobId(any(), anyString())).thenAnswer(inv -> {
            String id = inv.getArgument(1);
            if (this.jobsGeres.containsKey(id)) {
                return Mono.just(this.jobsGeres.get(id));
            }
            if (id.startsWith("job-")) {
                Job job = new Job();
                job.setId(id);
                job.setProjectId("projet-1");
                return Mono.just(job);
            }
            return Mono.empty();
        });
        Mockito.when(this.jobs.findRunByJobIdAndRunId(any(), anyString(), anyString())).thenAnswer(inv -> {
            JobRun found = new JobRun();
            found.setId(inv.getArgument(2));
            found.setStatus(this.statuts.getOrDefault((String) inv.getArgument(2), "running"));
            found.setUpdated(this.ecrits.get((String) inv.getArgument(2)));
            Map<String, Object> r = this.resultats.get((String) inv.getArgument(2));
            if (r != null) {
                Metadata metadata = new Metadata();
                metadata.set("results", r);
                found.setMetadata(metadata);
            }
            return Mono.just(found);
        });
        Mockito.when(this.jobs.updateRun(any(), any(Job.class), any(), any())).thenAnswer(inv -> {
            JobRun next = inv.getArgument(3);
            this.statuts.put(next.getId(), next.getStatus());
            return Mono.just(next);
        });
        Mockito.when(this.jobStore.findJobByJobId(any(), anyString())).thenAnswer(inv -> Mono.justOrEmpty(this.jobsGeres.get((String) inv.getArgument(1))));
        Mockito.when(this.jobStore.createJob(any(), any(), any())).thenAnswer(inv -> {
            Job job = inv.getArgument(2);
            this.jobsGeres.put(job.getId(), job);
            return Mono.just(job);
        });
        Mockito.when(this.jobStore.updateJob(any(), any())).thenAnswer(inv -> {
            Job job = inv.getArgument(1);
            this.jobsGeres.put(job.getId(), job);
            return Mono.just(job);
        });
        Mockito.when(this.jobStore.deleteRunForJob(any(), any(Job.class))).thenReturn(Mono.empty());
        Mockito.when(this.jobStore.deleteJob(any(), any())).thenAnswer(inv -> {
            this.jobsGeres.remove(inv.<Job>getArgument(1).getId());
            return Mono.empty();
        });
        Mockito.when(this.events.createEventForObjectTypeAndId(any(), any())).thenAnswer(inv -> {
            this.emis.add(inv.getArgument(1));
            return Mono.just(inv.getArgument(1));
        });
        Mockito.when(this.workflows.findWorkflowById(any(), anyString())).thenAnswer(inv -> Mono.justOrEmpty(this.wfs.get((String) inv.getArgument(1))));
        // Le statut d'un run de workflow est celui du magasin (la table workflow_run).
        Mockito.when(this.workflows.findRunByWorkflowIdAndRunId(any(), anyString(), anyString())).thenAnswer(inv -> {
            WorkflowRun run = this.runs.get((String) inv.getArgument(2));
            if (run == null || !run.getWorkflowId().equals(inv.getArgument(1))) {
                return Mono.empty();
            }
            run.setStatus(this.store.runs.get(run.getId()));
            return Mono.just(run);
        });
        Mockito.when(this.workflows.createRunForWorkflow(any(), any(), any())).thenAnswer(inv -> {
            Workflow wf = inv.getArgument(1);
            WorkflowRun child = inv.getArgument(2);
            child.setId("wr-" + wf.getId() + "-" + this.sequence.incrementAndGet());
            child.setWorkflowId(wf.getId());
            child.setProjectId(wf.getProjectId());
            this.runs.put(child.getId(), child);
            this.store.accept(new RunningWorkflowRun("energie-demo", wf.getId(), child.getId(), child.getInfrastructureId(), child.getCreated()));
            return Mono.just(child);
        });
    }

    /** Le faux exécuteur des étapes http : ses réponses, dans l'ordre des appels. */
    private final java.util.Deque<StepResult> answers = new java.util.concurrent.ConcurrentLinkedDeque<>();
    private final List<StepCall> calls = new CopyOnWriteArrayList<>();

    private WorkflowEngine engine() {
        WorkflowEngine engine = new WorkflowEngine(this.store, this.workflows, this.tenants, this.jobs, this.events, LeaderElection.ALWAYS,
                new LocalReplicaBus(), this.clock::get, this.jobStore, true, Duration.ofSeconds(5), Duration.ofHours(24),
                Duration.ofMinutes(2), 50, "http://localhost:8089");
        engine.setDetachedCalls(false);
        StepExecutor fake = new StepExecutor() {
            @Override
            public boolean supports(Task task) {
                return task instanceof HttpTask;
            }

            @Override
            public Mono<StepResult> start(StepCall call) {
                WorkflowEngineStepsTest.this.calls.add(call);
                StepResult next = WorkflowEngineStepsTest.this.answers.poll();
                return next == null ? Mono.just(new StepResult.Done(Map.of("path", String.valueOf(call.render(((HttpTask) call.task()).getPath()))), null))
                        : Mono.just(next);
            }
        };
        engine.setExecutors(List.of(fake, new ApprovalStepExecutor()));
        return engine;
    }

    private Workflow declare(String id, Workflow wf) {
        wf.setId(id);
        wf.setName(id);
        wf.setProjectId("projet-1");
        this.wfs.put(id, wf);
        return wf;
    }

    /** Un run racine du workflow {@code id}, accepté (running). */
    private String start(String id) {
        WorkflowRun run = new WorkflowRun();
        run.setId("wr-racine");
        run.setWorkflowId(id);
        run.setName(id);
        run.setInfrastructureId("infra-1");
        run.setProjectId("projet-1");
        run.setOwner("claire");
        run.setStatus("running");
        run.setCreated(T0);
        this.runs.put(run.getId(), run);
        this.store.accept(new RunningWorkflowRun("energie-demo", id, run.getId(), "infra-1", T0));
        return run.getId();
    }

    private void tick(WorkflowEngine engine) {
        engine.tick(this.clock.get()).block(Duration.ofSeconds(10));
    }

    private void later(Duration duration) {
        this.clock.set(this.clock.get().plus(duration));
    }

    private void finir(String jobId, String status) {
        this.lances.stream().filter(r -> r.getJobId().equals(jobId)).forEach(r -> this.statuts.put(r.getId(), status));
    }

    private List<String> jobsLances() {
        return this.lances.stream().map(JobRun::getJobId).toList();
    }

    private WorkflowRunStep etape(String runId, String task) {
        return this.store.steps.values().stream().filter(s -> s.workflowRunId().equals(runId) && s.taskName().equals(task))
                .max(java.util.Comparator.comparingInt(WorkflowRunStep::attempt)).orElse(null);
    }

    private String messageDeFin(String runId) {
        return this.emis.stream().filter(e -> runId.equals(e.getObjectId()) && e.getMetadata().any().get("step") == null
                        && !"started".equals(e.getType()))
                .map(Event::getMessage).findFirst().orElse(null);
    }


    private static <T extends Task> T named(T task, String name, String... depends) {
        task.setName(name);
        task.setDepends(depends.length == 0 ? null : List.of(depends));
        return task;
    }

    private static HttpTask http(String name, String path, String... depends) {
        HttpTask task = named(new HttpTask(), name, depends);
        task.setUrl("https://api.example.org");
        task.setPath(path);
        return task;
    }

    private static Map<String, Object> parametres(JobRun run) {
        Object json = run.getMetadata().any().get(graal.systems.system.RunAttempt.PARAMETERS_KEY);
        return json == null ? Map.of() : graal.systems.system.scheduler.planning.steps.WorkflowHttp.mapper().readValue(String.valueOf(json), Map.class);
    }

    @Test
    @DisplayName("les résultats d'un job deviennent ses sorties, lues par les paramètres de l'étape suivante et par un appel")
    void sortiesEtGabarits() {
        JobTask b = job("b", "a");
        b.setParameters(List.of("rows={{ steps.a.outputs.rows }}", "first={{ steps.a.outputs.files[0] }}", "region={{ params.region }}"));
        declare("wf-1", workflow(job("a"), b, http("notify", "/rows/{{ steps.b.outputs.n | default('0') }}", "b")));
        String run = start("wf-1");
        this.runs.get(run).setParameters(List.of("region=eu"));
        WorkflowEngine engine = engine();
        tick(engine);
        JobRun a = this.lances.getFirst();
        this.resultats.put(a.getId(), Map.of("rows", 42, "files", List.of("x.parquet", "y.parquet")));
        finir("job-a", "complete");
        tick(engine);
        assertThat(etape(run, "a").outputs()).containsEntry("rows", 42);
        JobRun lancementB = this.lances.get(1);
        assertThat(parametres(lancementB)).containsEntry("rows", "42").containsEntry("first", "x.parquet").containsEntry("region", "eu");
        this.resultats.put(lancementB.getId(), Map.of("n", 7));
        finir("job-b", "complete");
        tick(engine);
        tick(engine);
        assertThat(etape(run, "notify").status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(etape(run, "notify").outputs()).containsEntry("path", "/rows/7");
        assertThat(this.store.runs.get(run)).isEqualTo("complete");
    }

    @Test
    @DisplayName("étape externe : attente puis nouvelle interrogation à l'heure dite, l'état gardé ; puis réussite")
    void attenteEtInterrogation() {
        declare("wf-1", workflow(http("check", "/status")));
        String run = start("wf-1");
        this.answers.add(new StepResult.Pending(Map.of("ticket", "T-1"), "en cours", Duration.ofSeconds(30)));
        this.answers.add(new StepResult.Done(Map.of("ok", true), null));
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(etape(run, "check").status()).isEqualTo(WorkflowRunStep.RUNNING);
        assertThat(etape(run, "check").progress()).isEqualTo("en cours");
        later(Duration.ofSeconds(10));
        tick(engine);
        assertThat(this.calls).as("pas avant l'heure").hasSize(1);
        later(Duration.ofSeconds(25));
        tick(engine);
        assertThat(this.calls).hasSize(2);
        assertThat(this.calls.get(1).state()).containsEntry("ticket", "T-1").containsEntry("started", true);
        tick(engine);
        assertThat(this.store.runs.get(run)).isEqualTo("complete");
    }

    @Test
    @DisplayName("un démarrage noté sans résultat (graal-api arrêté pendant l'appel) échoue au plus une fois, puis la reprise s'applique")
    void demarragePerdu() {
        HttpTask call = http("post", "/x");
        call.setRetries(1);
        call.setRetryDelaySeconds(0);
        declare("wf-1", workflow(call));
        String run = start("wf-1");
        // La tentative 1 : réservée, démarrage noté, bail échu, aucun résultat.
        this.store.steps.put(run + "|post|1", new WorkflowRunStep(run, "energie-demo", "post", 1, null, null, WorkflowRunStep.RUNNING, null,
                T0, T0, null, null, Map.of("starting", true), T0, T0.minusSeconds(1), null));
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(etape(run, "post").attempt()).isEqualTo(2);
        assertThat(this.store.steps.get(run + "|post|1").error()).startsWith("lost:");
        assertThat(this.calls).as("la tentative perdue n'est jamais rejouée telle quelle").hasSize(1);
    }

    @Test
    @DisplayName("délai d'une étape externe : un capteur soft_fail est sauté, la suite part")
    void delaiDuCapteur() {
        WaitTask wait = named(new WaitTask(), "sensor");
        wait.setSensor(WaitTask.HTTP);
        wait.setUrl("https://api.example.org");
        wait.setTimeoutSeconds(60);
        wait.setSoftFail(true);
        declare("wf-1", workflow(wait, job("after", "sensor")));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        engine.setExecutors(List.of(new StepExecutor() {
            public boolean supports(Task task) {
                return task instanceof WaitTask;
            }

            public Mono<StepResult> start(StepCall call) {
                return Mono.just(new StepResult.Pending(Map.of(), "pas encore", Duration.ofSeconds(10)));
            }
        }));
        tick(engine);
        later(Duration.ofSeconds(61));
        tick(engine);
        assertThat(etape(run, "sensor").status()).isEqualTo(WorkflowRunStep.SKIPPED);
        tick(engine);
        assertThat(etape(run, "after")).as("toutes ses dépendances sautées : sautée aussi").isNotNull();
    }

    @Test
    @DisplayName("approbation : en attente sans interrogation, le lanceur est prévenu ; la décision termine l'étape")
    void approbation() {
        ApprovalTask approval = named(new ApprovalTask(), "ok", "a");
        approval.setMessage("Publier {{ steps.a.outputs.rows }} lignes ?");
        declare("wf-1", workflow(job("a"), approval, job("publish", "ok")));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        this.resultats.put(this.lances.getFirst().getId(), Map.of("rows", 3));
        finir("job-a", "complete");
        tick(engine);
        tick(engine);
        WorkflowRunStep waiting = etape(run, "ok");
        assertThat(waiting.status()).isEqualTo(WorkflowRunStep.RUNNING);
        assertThat(waiting.progress()).isEqualTo("waiting for approval: Publier 3 lignes ?");
        assertThat(waiting.nextPollAt()).isNull();
        assertThat(this.emis).extracting(Event::getMessage).anyMatch(m -> m.startsWith("Approval required for step ok"));
        later(Duration.ofHours(2));
        tick(engine);
        assertThat(jobsLances()).doesNotContain("job-publish");
        this.store.finish(run, "ok", 1, WorkflowRunStep.SUCCEEDED, null, Map.of("approved", true), null, this.clock.get()).block();
        tick(engine);
        assertThat(jobsLances()).contains("job-publish");
    }

    @Test
    @DisplayName("for_each : un élément par valeur, max_parallel à la fois, reprise par élément, sorties en liste")
    void eventail() {
        JobTask each = job("load");
        each.setForEach("{{ params.regions }}");
        each.setMaxParallel(2);
        each.setRetries(1);
        each.setRetryDelaySeconds(0);
        each.setParameters(List.of("region={{ item }}", "index={{ item_index }}"));
        declare("wf-1", workflow(each, job("end", "load")));
        String run = start("wf-1");
        this.runs.get(run).setParameters(List.of("regions=[\"eu\",\"us\",\"ap\"]"));
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(etape(run, "load").state()).containsEntry("items", List.of("eu", "us", "ap"));
        tick(engine);
        assertThat(this.lances).as("deux à la fois").hasSize(2);
        assertThat(parametres(this.lances.get(0))).containsEntry("region", "eu").containsEntry("index", "0");
        assertThat(this.lances.get(1).getName()).endsWith("/load[1]");
        this.statuts.put(this.lances.get(0).getId(), "complete");
        this.resultats.put(this.lances.get(0).getId(), Map.of("n", 1));
        this.statuts.put(this.lances.get(1).getId(), "failed");
        tick(engine);
        assertThat(this.lances).as("ap lancé, us repris").hasSize(4);
        this.lances.forEach(r -> this.statuts.put(r.getId(), "complete"));
        tick(engine);
        tick(engine);
        WorkflowRunStep parent = etape(run, "load");
        assertThat(parent.status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(parent.outputs()).containsEntry("count", 3);
        assertThat((List<?>) parent.outputs().get("items")).hasSize(3).first().isEqualTo(Map.of("n", 1));
        assertThat(jobsLances()).contains("job-end");
    }

    @Test
    @DisplayName("for_each : un élément qui épuise ses tentatives fait échouer l'étape, rien de nouveau ne part")
    void eventailEnEchec() {
        JobTask each = job("load");
        each.setForEach("[1, 2, 3]");
        each.setMaxParallel(1);
        declare("wf-1", workflow(each));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        tick(engine);
        finir("job-load", "failed");
        tick(engine);
        tick(engine);
        assertThat(this.lances).hasSize(1);
        assertThat(etape(run, "load").status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(etape(run, "load").error()).contains("1/3 item(s) failed: load[0]");
        tick(engine);
        assertThat(this.store.runs.get(run)).isEqualTo("failed");
    }

    @Test
    @DisplayName("max_parallel_tasks = 1 : deux branches indépendantes partent l'une après l'autre")
    void plafondDuRun() {
        Workflow wf = workflow(job("a"), job("b"));
        wf.setMaxParallelTasks(1);
        declare("wf-1", wf);
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a");
        tick(engine);
        assertThat(jobsLances()).as("tant que a tourne").containsExactly("job-a");
        finir("job-a", "complete");
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a", "job-b");
        finir("job-b", "complete");
        tick(engine);
        assertThat(this.store.runs.get(run)).isEqualTo("complete");
    }

    @Test
    @DisplayName("sans max_parallel_tasks : 16 étapes en vol au plus (décision du 2026-11-05), réglable par la plateforme")
    void plafondParDefaut() {
        JobTask[] tasks = java.util.stream.IntStream.range(0, 20).mapToObj(i -> job("t" + i)).toArray(JobTask[]::new);
        declare("wf-1", workflow(tasks));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(jobsLances()).hasSize(16);
        engine.setDefaultMaxParallelTasks(17);
        tick(engine);
        assertThat(jobsLances()).hasSize(17);
    }

    @Test
    @DisplayName("verrou nommé : deux étapes du même verrou ne tournent jamais ensemble, même dans deux runs")
    void verrou() {
        JobTask a = job("a");
        a.setLock("dlt-state");
        JobTask b = job("b");
        b.setLock("dlt-state");
        declare("wf-1", workflow(a, b));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a");
        assertThat(etape(run, "a").lockName()).isEqualTo("dlt-state");
        finir("job-a", "complete");
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a", "job-b");
    }

    @Test
    @DisplayName("cible par étape : l'infrastructure de l'étape remplace celle du run")
    void cibleParEtape() {
        JobTask a = job("a");
        a.setInfrastructureId("infra-gpu");
        declare("wf-1", workflow(a, job("b")));
        start("wf-1");
        tick(engine());
        assertThat(this.lances).extracting(JobRun::getInfrastructureId).containsExactlyInAnyOrder("infra-gpu", "infra-1");
    }

    @Test
    @DisplayName("un gabarit qui ne se rend pas fait échouer la tentative en le disant, sans lancer de run")
    void gabaritInvalide() {
        JobTask a = job("a");
        a.setParameters(List.of("n={{ len(true) }}"));
        declare("wf-1", workflow(a));
        String run = start("wf-1");
        this.runs.get(run).setParameters(List.of("x=1"));
        WorkflowEngine engine = engine();
        engine.tick(this.clock.get()).block();
        assertThat(this.lances).isEmpty();
        assertThat(etape(run, "a").status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(etape(run, "a").error()).startsWith("template: len()");
    }

    @Test
    @DisplayName("plafond d'appels par locataire : au-delà, l'appel attend le tic suivant, rien n'est perdu")
    void plafondParLocataire() throws Exception {
        declare("wf-1", workflow(http("a", "/a"), http("b", "/b")));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        engine.setDetachedCalls(true);
        engine.setMaxCallsPerTenant(1);
        reactor.core.publisher.Sinks.One<StepResult> held = reactor.core.publisher.Sinks.one();
        java.util.concurrent.CountDownLatch first = new java.util.concurrent.CountDownLatch(1);
        engine.setExecutors(List.of(new StepExecutor() {
            public boolean supports(Task task) {
                return task instanceof HttpTask;
            }

            public Mono<StepResult> start(StepCall call) {
                WorkflowEngineStepsTest.this.calls.add(call);
                first.countDown();
                return "a".equals(call.task().getName()) ? held.asMono() : Mono.just(new StepResult.Done(Map.of(), null));
            }
        }));
        tick(engine);
        assertThat(first.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        Thread.sleep(200);
        assertThat(this.calls).as("b attend : le locataire a déjà un appel en vol").extracting(c -> c.task().getName()).containsExactly("a");
        held.tryEmitValue(new StepResult.Done(Map.of(), null));
        for (int i = 0; i < 50 && !WorkflowRunStep.SUCCEEDED.equals(etape(run, "a").status()); i++) {
            Thread.sleep(50);
        }
        tick(engine);
        for (int i = 0; i < 50 && this.calls.size() < 2; i++) {
            Thread.sleep(50);
        }
        assertThat(this.calls).extracting(c -> c.task().getName()).containsExactly("a", "b");
    }

    // ------------------------------------------------------------------ success_condition d'un job ou d'un script (2026-11-05)

    @Test
    @DisplayName("success_condition vraie : l'étape réussit, ses résultats deviennent ses sorties ; elle lit aussi params")
    void conditionDeReussiteVraie() {
        JobTask extract = job("extract");
        extract.setSuccessCondition("results.rows_extracted >= 100 && outputs.mode == params.mode");
        declare("wf-1", workflow(extract, job("load", "extract")));
        String run = start("wf-1");
        this.runs.get(run).setParameters(List.of("mode=full")); // un paramètre est une chaîne : jamais comparé à un nombre
        WorkflowEngine engine = engine();
        tick(engine);
        this.resultats.put(this.lances.getFirst().getId(), Map.of("rows_extracted", 150, "mode", "full"));
        finir("job-extract", "complete");
        tick(engine);
        assertThat(etape(run, "extract").status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(etape(run, "extract").error()).isNull();
        assertThat(etape(run, "extract").outputs()).containsEntry("rows_extracted", 150);
        assertThat(jobsLances()).containsExactly("job-extract", "job-load");
    }

    @Test
    @DisplayName("success_condition fausse : la TENTATIVE échoue avec une raison lisible, le run de job reste complete, la reprise relance un run")
    void conditionDeReussiteFausseEtReprise() {
        JobTask extract = job("extract");
        extract.setSuccessCondition("results.rows_extracted >= 100");
        extract.setRetries(1);
        extract.setRetryDelaySeconds(0);
        declare("wf-1", workflow(extract, job("load", "extract")));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        JobRun premier = this.lances.getFirst();
        this.resultats.put(premier.getId(), Map.of("rows_extracted", 0));
        finir("job-extract", "complete");
        tick(engine);
        WorkflowRunStep tentative1 = this.store.steps.values().stream()
                .filter(s -> s.taskName().equals("extract") && s.attempt() == 1).findFirst().orElseThrow();
        assertThat(tentative1.status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(tentative1.error()).isEqualTo("success_condition false: results.rows_extracted = 0");
        assertThat(tentative1.outputs()).as("les résultats restent lisibles").containsEntry("rows_extracted", 0);
        assertThat(this.statuts.get(premier.getId())).as("le run de job n'est pas touché").isEqualTo("complete");
        assertThat(this.emis).extracting(Event::getMessage)
                .contains("Step extract (attempt 1) failed: success_condition false: results.rows_extracted = 0");

        assertThat(this.lances).as("la reprise lance un nouveau run").hasSize(2);
        assertThat(this.lances.get(1).getJobId()).isEqualTo("job-extract");
        this.resultats.put(this.lances.get(1).getId(), Map.of("rows_extracted", 1000));
        this.statuts.put(this.lances.get(1).getId(), "complete");
        tick(engine);
        assertThat(etape(run, "extract").attempt()).isEqualTo(2);
        assertThat(etape(run, "extract").status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(jobsLances()).containsExactly("job-extract", "job-extract", "job-load");
        finir("job-load", "complete");
        tick(engine);
        assertThat(this.store.runs.get(run)).isEqualTo("complete");
    }

    @Test
    @DisplayName("success_condition sur un résultat absent (aucune ligne GRAAL_RUN_RESULTS) : l'étape échoue, sans reprise le run échoue")
    void conditionDeReussiteResultatAbsent() {
        JobTask extract = job("extract");
        extract.setSuccessCondition("results.rows_extracted != 0");
        declare("wf-1", workflow(extract, job("load", "extract")));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        finir("job-extract", "complete");
        tick(engine);
        assertThat(etape(run, "extract").status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(etape(run, "extract").error()).isEqualTo("success_condition not evaluable: results.rows_extracted is absent");
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-extract");
        assertThat(this.store.runs.get(run)).isEqualTo("failed");
    }

    @Test
    @DisplayName("success_condition : le statut complete arrive AVEC les résultats (2026-11-26) — la condition les lit au premier relevé")
    void conditionDeReussiteLitLesResultatsDuComplete() {
        JobTask extract = job("extract");
        extract.setSuccessCondition("results.status == \"success\"");
        declare("wf-1", workflow(extract));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        this.resultats.put(this.lances.getFirst().getId(), Map.of("status", "success"));
        finir("job-extract", "complete");
        tick(engine);
        assertThat(etape(run, "extract").status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(etape(run, "extract").attempt()).isEqualTo(1);
    }

    @Test
    @DisplayName("success_condition : un run complete sans résultats échoue « is absent » au premier relevé — plus de délai de grâce (2026-11-26)")
    void conditionDeReussiteSansResultatsEchoueAussitot() {
        JobTask extract = job("extract");
        extract.setSuccessCondition("results.status == \"success\"");
        declare("wf-1", workflow(extract));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        this.ecrits.put(this.lances.getFirst().getId(), this.clock.get());
        finir("job-extract", "complete");
        tick(engine);
        assertThat(etape(run, "extract").status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(etape(run, "extract").error()).isEqualTo("success_condition not evaluable: results.status is absent");
    }

    @Test
    @DisplayName("success_condition non évaluable (comparaison d'une chaîne à un nombre) : la tentative échoue et le dit")
    void conditionDeReussiteNonEvaluable() {
        JobTask extract = job("extract");
        extract.setSuccessCondition("results.rows_extracted > 10");
        declare("wf-1", workflow(extract));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        this.resultats.put(this.lances.getFirst().getId(), Map.of("rows_extracted", "beaucoup"));
        finir("job-extract", "complete");
        tick(engine);
        assertThat(etape(run, "extract").status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(etape(run, "extract").error()).startsWith("success_condition not evaluable: ")
                .contains("compare deux nombres ou deux chaînes");
    }

    @Test
    @DisplayName("success_condition d'un run en échec : jamais évaluée, l'échec reste celui du run")
    void conditionDeReussiteRunEnEchec() {
        JobTask extract = job("extract");
        extract.setSuccessCondition("results.rows_extracted >= 1");
        declare("wf-1", workflow(extract));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        finir("job-extract", "failed");
        tick(engine);
        assertThat(etape(run, "extract").error()).isEqualTo("job run failed");
    }

    @Test
    @DisplayName("success_condition d'un script : même règle, sur les résultats du run du job géré")
    void conditionDeReussiteScript() {
        graal.systems.system.ScriptTask verif = named(new graal.systems.system.ScriptTask(), "verif");
        verif.setScript("echo 'GRAAL_RUN_RESULTS {\"ok\": false}'");
        verif.setSuccessCondition("results.ok");
        declare("wf-1", workflow(verif));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        String jobId = WorkflowScriptJobs.jobId("energie-demo", "wf-1", "verif");
        this.resultats.put(this.lances.getFirst().getId(), Map.of("ok", false));
        finir(jobId, "complete");
        tick(engine);
        assertThat(etape(run, "verif").status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(etape(run, "verif").error()).isEqualTo("success_condition false: results.ok = false");
    }

    @Test
    @DisplayName("success_condition d'un élément de for_each : lit item, et seul l'élément refusé échoue")
    void conditionDeReussiteEventail() {
        JobTask each = job("load");
        each.setForEach("[\"eu\", \"us\"]");
        each.setSuccessCondition("results.region == item && results.rows > 0");
        declare("wf-1", workflow(each));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        tick(engine);
        assertThat(this.lances).hasSize(2);
        this.resultats.put(this.lances.get(0).getId(), Map.of("region", "eu", "rows", 3));
        this.resultats.put(this.lances.get(1).getId(), Map.of("region", "eu", "rows", 3));
        this.lances.forEach(r -> this.statuts.put(r.getId(), "complete"));
        tick(engine);
        assertThat(etape(run, "load[0]").status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(etape(run, "load[1]").status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(etape(run, "load[1]").error()).isEqualTo("success_condition false: results.region = \"eu\", results.rows = 3");
    }

    @Test
    @DisplayName("ADR 0102 §7 : un run déjà lancé dont une étape agent nomme un fournisseur retiré échoue, nommé, sans rien appeler")
    void fournisseurRetireEnVol() {
        AgentTask agent = named(new AgentTask(), "fix", "a");
        agent.setProvider("plateforme_tierce");
        agent.setPrompt("Corriger");
        agent.setConnectionId("c-1");
        declare("wf-1", workflow(job("a"), agent));
        String run = start("wf-1");
        tick(engine());
        assertThat(this.store.runs.get(run)).isEqualTo("failed");
        assertThat(messageDeFin(run)).contains("graphe invalide").contains("étape « fix » : provider « plateforme_tierce » inconnu (a2a, llm)");
        assertThat(this.lances).as("aucun job lancé").isEmpty();
        assertThat(this.calls).as("aucun appel").isEmpty();
    }
}

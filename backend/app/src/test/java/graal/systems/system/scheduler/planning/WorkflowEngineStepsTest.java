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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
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
import java.util.stream.Stream;

import static graal.systems.system.domain.WorkflowDagTest.job;
import static graal.systems.system.domain.WorkflowDagTest.workflow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * ADR 0102 in the database engine: step outputs and templates, external steps (call, wait, lost start,
 * timeout), approval, for_each, max_parallel_tasks, named locks, per-step target. Same test bench as
 * {@link WorkflowEngineTaskTypesTest}; a fake executor for the http steps, called within the tick.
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
    /** jobRunId → job run status. */
    private final Map<String, String> statuses = new ConcurrentHashMap<>();
    /** jobRunId → results published by the run. */
    private final Map<String, Map<String, Object>> results = new ConcurrentHashMap<>();
    /** The last write of each job run (`updated`); absent = old, the condition is evaluated at once. */
    private final Map<String, Instant> writtenEntries = new ConcurrentHashMap<>();
    private final List<JobRun> lances = new CopyOnWriteArrayList<>();
    private final List<Event> emitted = new CopyOnWriteArrayList<>();
    /** The managed jobs written to the job store. */
    private final Map<String, Job> managedJobs = new ConcurrentHashMap<>();
    private final Map<String, Workflow> wfs = new ConcurrentHashMap<>();
    /** The workflow runs, by id. */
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
        // The project's jobs; a managed job only exists if it was written to the store.
        Mockito.when(this.jobs.findJobByJobId(any(), anyString())).thenAnswer(inv -> {
            String id = inv.getArgument(1);
            if (this.managedJobs.containsKey(id)) {
                return Mono.just(this.managedJobs.get(id));
            }
            if (id.startsWith("job-")) {
                Job job = new Job();
                job.setId(id);
                job.setProjectId("project-1");
                return Mono.just(job);
            }
            return Mono.empty();
        });
        Mockito.when(this.jobs.findRunByJobIdAndRunId(any(), anyString(), anyString())).thenAnswer(inv -> {
            JobRun found = new JobRun();
            found.setId(inv.getArgument(2));
            found.setStatus(this.statuses.getOrDefault((String) inv.getArgument(2), "running"));
            found.setUpdated(this.writtenEntries.get((String) inv.getArgument(2)));
            Map<String, Object> r = this.results.get((String) inv.getArgument(2));
            if (r != null) {
                Metadata metadata = new Metadata();
                metadata.set("results", r);
                found.setMetadata(metadata);
            }
            return Mono.just(found);
        });
        Mockito.when(this.jobs.updateRun(any(), any(Job.class), any(), any())).thenAnswer(inv -> {
            JobRun next = inv.getArgument(3);
            this.statuses.put(next.getId(), next.getStatus());
            return Mono.just(next);
        });
        Mockito.when(this.jobStore.findJobByJobId(any(), anyString())).thenAnswer(inv -> Mono.justOrEmpty(this.managedJobs.get((String) inv.getArgument(1))));
        Mockito.when(this.jobStore.createJob(any(), any(), any())).thenAnswer(inv -> {
            Job job = inv.getArgument(2);
            this.managedJobs.put(job.getId(), job);
            return Mono.just(job);
        });
        Mockito.when(this.jobStore.updateJob(any(), any())).thenAnswer(inv -> {
            Job job = inv.getArgument(1);
            this.managedJobs.put(job.getId(), job);
            return Mono.just(job);
        });
        Mockito.when(this.jobStore.deleteRunForJob(any(), any(Job.class))).thenReturn(Mono.empty());
        Mockito.when(this.jobStore.deleteJob(any(), any())).thenAnswer(inv -> {
            this.managedJobs.remove(inv.<Job>getArgument(1).getId());
            return Mono.empty();
        });
        Mockito.when(this.events.createEventForObjectTypeAndId(any(), any())).thenAnswer(inv -> {
            this.emitted.add(inv.getArgument(1));
            return Mono.just(inv.getArgument(1));
        });
        Mockito.when(this.workflows.findWorkflowById(any(), anyString())).thenAnswer(inv -> Mono.justOrEmpty(this.wfs.get((String) inv.getArgument(1))));
        // A workflow run's status is that of the store (the workflow_run table).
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

    /** The fake executor of the http steps: its responses, in the order of the calls. */
    private final java.util.Deque<StepResult> answers = new java.util.concurrent.ConcurrentLinkedDeque<>();
    private final List<StepCall> calls = new CopyOnWriteArrayList<>();
    /** What its next call throws instead of answering. */
    private final AtomicReference<Throwable> thrown = new AtomicReference<>();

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
                Throwable failure = WorkflowEngineStepsTest.this.thrown.getAndSet(null);
                if (failure != null) {
                    return Mono.error(failure);
                }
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
        wf.setProjectId("project-1");
        this.wfs.put(id, wf);
        return wf;
    }

    /** A root run of the workflow {@code id}, accepted (running). */
    private String start(String id) {
        WorkflowRun run = new WorkflowRun();
        run.setId("wr-root");
        run.setWorkflowId(id);
        run.setName(id);
        run.setInfrastructureId("infra-1");
        run.setProjectId("project-1");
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

    private void complete(String jobId, String status) {
        this.lances.stream().filter(r -> r.getJobId().equals(jobId)).forEach(r -> this.statuses.put(r.getId(), status));
    }

    private List<String> jobsLances() {
        return this.lances.stream().map(JobRun::getJobId).toList();
    }

    private WorkflowRunStep runStep(String runId, String task) {
        return this.store.steps.values().stream().filter(s -> s.workflowRunId().equals(runId) && s.taskName().equals(task))
                .max(java.util.Comparator.comparingInt(WorkflowRunStep::attempt)).orElse(null);
    }

    private String endMessage(String runId) {
        return this.emitted.stream().filter(e -> runId.equals(e.getObjectId()) && e.getMetadata().any().get("step") == null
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

    private static Map<String, Object> params(JobRun run) {
        Object json = run.getMetadata().any().get(graal.systems.system.RunAttempt.PARAMETERS_KEY);
        return json == null ? Map.of() : graal.systems.system.scheduler.planning.steps.WorkflowHttp.mapper().readValue(String.valueOf(json), Map.class);
    }

    @Test
    @DisplayName("the results of a job become its outputs, read by the parameters of the next step and by a call")
    void outputsAndTemplates() {
        JobTask b = job("b", "a");
        b.setParameters(List.of("rows={{ steps.a.outputs.rows }}", "first={{ steps.a.outputs.files[0] }}", "region={{ params.region }}"));
        declare("wf-1", workflow(job("a"), b, http("notify", "/rows/{{ steps.b.outputs.n | default('0') }}", "b")));
        String run = start("wf-1");
        this.runs.get(run).setParameters(List.of("region=eu"));
        WorkflowEngine engine = engine();
        tick(engine);
        JobRun a = this.lances.getFirst();
        this.results.put(a.getId(), Map.of("rows", 42, "files", List.of("x.parquet", "y.parquet")));
        complete("job-a", "complete");
        tick(engine);
        assertThat(runStep(run, "a").outputs()).containsEntry("rows", 42);
        JobRun launchB = this.lances.get(1);
        assertThat(params(launchB)).containsEntry("rows", "42").containsEntry("first", "x.parquet").containsEntry("region", "eu");
        this.results.put(launchB.getId(), Map.of("n", 7));
        complete("job-b", "complete");
        tick(engine);
        tick(engine);
        assertThat(runStep(run, "notify").status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(runStep(run, "notify").outputs()).containsEntry("path", "/rows/7");
        assertThat(this.store.runs.get(run)).isEqualTo("complete");
    }

    @Test
    @DisplayName("external step: wait then new poll at the stated time, state kept; then success")
    void waitAndPoll() {
        declare("wf-1", workflow(http("check", "/status")));
        String run = start("wf-1");
        this.answers.add(new StepResult.Pending(Map.of("ticket", "T-1"), "in progress", Duration.ofSeconds(30)));
        this.answers.add(new StepResult.Done(Map.of("ok", true), null));
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(runStep(run, "check").status()).isEqualTo(WorkflowRunStep.RUNNING);
        assertThat(runStep(run, "check").progress()).isEqualTo("in progress");
        later(Duration.ofSeconds(10));
        tick(engine);
        assertThat(this.calls).as("not before the time").hasSize(1);
        later(Duration.ofSeconds(25));
        tick(engine);
        assertThat(this.calls).hasSize(2);
        assertThat(this.calls.get(1).state()).containsEntry("ticket", "T-1").containsEntry("started", true);
        tick(engine);
        assertThat(this.store.runs.get(run)).isEqualTo("complete");
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource
    @DisplayName("a call that throws: the step shows a refusal or what the network said, never the internals of the platform")
    void aCallThatThrows(Throwable failure, String shown) {
        declare("wf-1", workflow(http("check", "/status")));
        String run = start("wf-1");
        this.thrown.set(failure);

        tick(engine());

        assertThat(runStep(run, "check").status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(runStep(run, "check").error()).isEqualTo(shown);
    }

    static Stream<Arguments> aCallThatThrows() {
        String internal = "The launch failed for a reason internal to the platform";
        return Stream.of(
                Arguments.of(new IllegalStateException("connection to 10.0.0.7:5432 refused"), internal),
                Arguments.of(new org.springframework.dao.DataIntegrityViolationException("insert into s_system.workflow_run_step"), internal),
                Arguments.of(new NullPointerException("Cannot invoke \"graal.systems.system.Job.getId()\""), internal),
                Arguments.of(new IllegalArgumentException("destination refused: host is not allowed"), "destination refused: host is not allowed"),
                Arguments.of(new java.net.UnknownHostException("api.example.org"), "api.example.org"),
                Arguments.of(new java.io.EOFException(), "EOFException"),
                Arguments.of(new java.net.ConnectException("10.0.0.7:443"), "unreachable: ConnectException"),
                Arguments.of(new graal.systems.core.FeatureDisabledException("connections"),
                        new graal.systems.core.FeatureDisabledException("connections").getMessage()));
    }

    @Test
    @DisplayName("a start recorded without a result (graal-api stopped during the call) fails at most once, then the retry applies")
    void lostStart() {
        HttpTask call = http("post", "/x");
        call.setRetries(1);
        call.setRetryDelaySeconds(0);
        declare("wf-1", workflow(call));
        String run = start("wf-1");
        // Attempt 1: reserved, start noted, lease expired, no result.
        this.store.steps.put(run + "|post|1", new WorkflowRunStep(run, "energie-demo", "post", 1, null, null, WorkflowRunStep.RUNNING, null,
                T0, T0, null, null, Map.of("starting", true), T0, T0.minusSeconds(1), null));
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(runStep(run, "post").attempt()).isEqualTo(2);
        assertThat(this.store.steps.get(run + "|post|1").error()).startsWith("lost:");
        assertThat(this.calls).as("the lost attempt is never replayed as is").hasSize(1);
    }

    @Test
    @DisplayName("external step timeout: a soft_fail sensor is skipped, the rest starts")
    void sensorTimeout() {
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
                return Mono.just(new StepResult.Pending(Map.of(), "not yet", Duration.ofSeconds(10)));
            }
        }));
        tick(engine);
        later(Duration.ofSeconds(61));
        tick(engine);
        assertThat(runStep(run, "sensor").status()).isEqualTo(WorkflowRunStep.SKIPPED);
        tick(engine);
        assertThat(runStep(run, "after")).as("all its dependencies skipped: skipped too").isNotNull();
    }

    @Test
    @DisplayName("approval: waiting without polling, the launcher is notified; the decision finishes the step")
    void approvalRequest() {
        ApprovalTask approval = named(new ApprovalTask(), "ok", "a");
        approval.setMessage("Publish {{ steps.a.outputs.rows }} rows?");
        declare("wf-1", workflow(job("a"), approval, job("publish", "ok")));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        this.results.put(this.lances.getFirst().getId(), Map.of("rows", 3));
        complete("job-a", "complete");
        tick(engine);
        tick(engine);
        WorkflowRunStep waiting = runStep(run, "ok");
        assertThat(waiting.status()).isEqualTo(WorkflowRunStep.RUNNING);
        assertThat(waiting.progress()).isEqualTo("waiting for approval: Publish 3 rows?");
        assertThat(waiting.nextPollAt()).isNull();
        assertThat(this.emitted).extracting(Event::getMessage).anyMatch(m -> m.startsWith("Approval required for step ok"));
        later(Duration.ofHours(2));
        tick(engine);
        assertThat(jobsLances()).doesNotContain("job-publish");
        this.store.finish(run, "ok", 1, WorkflowRunStep.SUCCEEDED, null, Map.of("approved", true), null, this.clock.get()).block();
        tick(engine);
        assertThat(jobsLances()).contains("job-publish");
    }

    @Test
    @DisplayName("for_each: one item per value, max_parallel at a time, retry per item, outputs as a list")
    void fanOut() {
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
        assertThat(runStep(run, "load").state()).containsEntry("items", List.of("eu", "us", "ap"));
        tick(engine);
        assertThat(this.lances).as("two at a time").hasSize(2);
        assertThat(params(this.lances.get(0))).containsEntry("region", "eu").containsEntry("index", "0");
        assertThat(this.lances.get(1).getName()).endsWith("/load[1]");
        this.statuses.put(this.lances.get(0).getId(), "complete");
        this.results.put(this.lances.get(0).getId(), Map.of("n", 1));
        this.statuses.put(this.lances.get(1).getId(), "failed");
        tick(engine);
        assertThat(this.lances).as("ap launched, us retried").hasSize(4);
        this.lances.forEach(r -> this.statuses.put(r.getId(), "complete"));
        tick(engine);
        tick(engine);
        WorkflowRunStep parent = runStep(run, "load");
        assertThat(parent.status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(parent.outputs()).containsEntry("count", 3);
        assertThat((List<?>) parent.outputs().get("items")).hasSize(3).first().isEqualTo(Map.of("n", 1));
        assertThat(jobsLances()).contains("job-end");
    }

    @Test
    @DisplayName("for_each: an item that exhausts its attempts fails the step, nothing new starts")
    void failedFanOut() {
        JobTask each = job("load");
        each.setForEach("[1, 2, 3]");
        each.setMaxParallel(1);
        declare("wf-1", workflow(each));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        tick(engine);
        complete("job-load", "failed");
        tick(engine);
        tick(engine);
        assertThat(this.lances).hasSize(1);
        assertThat(runStep(run, "load").status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(runStep(run, "load").error()).contains("1/3 item(s) failed: load[0]");
        tick(engine);
        assertThat(this.store.runs.get(run)).isEqualTo("failed");
    }

    @Test
    @DisplayName("max_parallel_tasks = 1: two independent branches start one after the other")
    void runCap() {
        Workflow wf = workflow(job("a"), job("b"));
        wf.setMaxParallelTasks(1);
        declare("wf-1", wf);
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a");
        tick(engine);
        assertThat(jobsLances()).as("while a is running").containsExactly("job-a");
        complete("job-a", "complete");
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a", "job-b");
        complete("job-b", "complete");
        tick(engine);
        assertThat(this.store.runs.get(run)).isEqualTo("complete");
    }

    @Test
    @DisplayName("without max_parallel_tasks: 16 steps in flight at most (decision of 2026-11-05), adjustable by the platform")
    void defaultCap() {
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
    @DisplayName("named lock: two steps with the same lock never run together, even in two runs")
    void lock() {
        JobTask a = job("a");
        a.setLock("dlt-state");
        JobTask b = job("b");
        b.setLock("dlt-state");
        declare("wf-1", workflow(a, b));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a");
        assertThat(runStep(run, "a").lockName()).isEqualTo("dlt-state");
        complete("job-a", "complete");
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a", "job-b");
    }

    @Test
    @DisplayName("target per step: the step's infrastructure replaces the run's")
    void targetByStep() {
        JobTask a = job("a");
        a.setInfrastructureId("infra-gpu");
        declare("wf-1", workflow(a, job("b")));
        start("wf-1");
        tick(engine());
        assertThat(this.lances).extracting(JobRun::getInfrastructureId).containsExactlyInAnyOrder("infra-gpu", "infra-1");
    }

    @Test
    @DisplayName("a template that does not render fails the attempt and says so, without launching a run")
    void invalidTemplate() {
        JobTask a = job("a");
        a.setParameters(List.of("n={{ len(true) }}"));
        declare("wf-1", workflow(a));
        String run = start("wf-1");
        this.runs.get(run).setParameters(List.of("x=1"));
        WorkflowEngine engine = engine();
        engine.tick(this.clock.get()).block();
        assertThat(this.lances).isEmpty();
        assertThat(runStep(run, "a").status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(runStep(run, "a").error()).startsWith("template: len()");
    }

    @Test
    @DisplayName("call cap per tenant: beyond it, the call waits for the next tick, nothing is lost")
    void capPerTenant() throws Exception {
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
        assertThat(this.calls).as("b waits: the tenant already has one call in flight").extracting(c -> c.task().getName()).containsExactly("a");
        held.tryEmitValue(new StepResult.Done(Map.of(), null));
        for (int i = 0; i < 50 && !WorkflowRunStep.SUCCEEDED.equals(runStep(run, "a").status()); i++) {
            Thread.sleep(50);
        }
        tick(engine);
        for (int i = 0; i < 50 && this.calls.size() < 2; i++) {
            Thread.sleep(50);
        }
        assertThat(this.calls).extracting(c -> c.task().getName()).containsExactly("a", "b");
    }

    // ------------------------------------------------------------------ success_condition of a job or script (2026-11-05)

    @Test
    @DisplayName("success_condition true: the step succeeds, its results become its outputs; it also reads params")
    void successConditionTrue() {
        JobTask extract = job("extract");
        extract.setSuccessCondition("results.rows_extracted >= 100 && outputs.mode == params.mode");
        declare("wf-1", workflow(extract, job("load", "extract")));
        String run = start("wf-1");
        this.runs.get(run).setParameters(List.of("mode=full")); // a parameter is a string: never compared to a number
        WorkflowEngine engine = engine();
        tick(engine);
        this.results.put(this.lances.getFirst().getId(), Map.of("rows_extracted", 150, "mode", "full"));
        complete("job-extract", "complete");
        tick(engine);
        assertThat(runStep(run, "extract").status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(runStep(run, "extract").error()).isNull();
        assertThat(runStep(run, "extract").outputs()).containsEntry("rows_extracted", 150);
        assertThat(jobsLances()).containsExactly("job-extract", "job-load");
    }

    @Test
    @DisplayName("success_condition false: the ATTEMPT fails with a readable reason, the job run stays complete, the retry launches a run")
    void successConditionFalseAndRetry() {
        JobTask extract = job("extract");
        extract.setSuccessCondition("results.rows_extracted >= 100");
        extract.setRetries(1);
        extract.setRetryDelaySeconds(0);
        declare("wf-1", workflow(extract, job("load", "extract")));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        JobRun firstOne = this.lances.getFirst();
        this.results.put(firstOne.getId(), Map.of("rows_extracted", 0));
        complete("job-extract", "complete");
        tick(engine);
        WorkflowRunStep attempt1 = this.store.steps.values().stream()
                .filter(s -> s.taskName().equals("extract") && s.attempt() == 1).findFirst().orElseThrow();
        assertThat(attempt1.status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(attempt1.error()).isEqualTo("success_condition false: results.rows_extracted = 0");
        assertThat(attempt1.outputs()).as("the results remain readable").containsEntry("rows_extracted", 0);
        assertThat(this.statuses.get(firstOne.getId())).as("the job run is not touched").isEqualTo("complete");
        assertThat(this.emitted).extracting(Event::getMessage)
                .contains("Step extract (attempt 1) failed: success_condition false: results.rows_extracted = 0");

        assertThat(this.lances).as("the retry launches a new run").hasSize(2);
        assertThat(this.lances.get(1).getJobId()).isEqualTo("job-extract");
        this.results.put(this.lances.get(1).getId(), Map.of("rows_extracted", 1000));
        this.statuses.put(this.lances.get(1).getId(), "complete");
        tick(engine);
        assertThat(runStep(run, "extract").attempt()).isEqualTo(2);
        assertThat(runStep(run, "extract").status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(jobsLances()).containsExactly("job-extract", "job-extract", "job-load");
        complete("job-load", "complete");
        tick(engine);
        assertThat(this.store.runs.get(run)).isEqualTo("complete");
    }

    @Test
    @DisplayName("success_condition on an absent result (no GRAAL_RUN_RESULTS line): the step fails, without retry the run fails")
    void successConditionMissingResult() {
        JobTask extract = job("extract");
        extract.setSuccessCondition("results.rows_extracted != 0");
        declare("wf-1", workflow(extract, job("load", "extract")));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        complete("job-extract", "complete");
        tick(engine);
        assertThat(runStep(run, "extract").status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(runStep(run, "extract").error()).isEqualTo("success_condition not evaluable: results.rows_extracted is absent");
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-extract");
        assertThat(this.store.runs.get(run)).isEqualTo("failed");
    }

    @Test
    @DisplayName("success_condition: the complete status arrives WITH the results (2026-11-26) — the condition reads them on the first poll")
    void successConditionReadsTheResultsOfComplete() {
        JobTask extract = job("extract");
        extract.setSuccessCondition("results.status == \"success\"");
        declare("wf-1", workflow(extract));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        this.results.put(this.lances.getFirst().getId(), Map.of("status", "success"));
        complete("job-extract", "complete");
        tick(engine);
        assertThat(runStep(run, "extract").status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(runStep(run, "extract").attempt()).isEqualTo(1);
    }

    @Test
    @DisplayName("success_condition: a complete run without results fails 'is absent' on the first poll — no more grace period (2026-11-26)")
    void successConditionWithoutResultsFailsAtOnce() {
        JobTask extract = job("extract");
        extract.setSuccessCondition("results.status == \"success\"");
        declare("wf-1", workflow(extract));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        this.writtenEntries.put(this.lances.getFirst().getId(), this.clock.get());
        complete("job-extract", "complete");
        tick(engine);
        assertThat(runStep(run, "extract").status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(runStep(run, "extract").error()).isEqualTo("success_condition not evaluable: results.status is absent");
    }

    @Test
    @DisplayName("success_condition not evaluable (comparing a string to a number): the attempt fails and says so")
    void successConditionNotEvaluable() {
        JobTask extract = job("extract");
        extract.setSuccessCondition("results.rows_extracted > 10");
        declare("wf-1", workflow(extract));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        this.results.put(this.lances.getFirst().getId(), Map.of("rows_extracted", "many"));
        complete("job-extract", "complete");
        tick(engine);
        assertThat(runStep(run, "extract").status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(runStep(run, "extract").error()).startsWith("success_condition not evaluable: ")
                .contains("compares two numbers or two strings");
    }

    @Test
    @DisplayName("success_condition of a failed run: never evaluated, the failure remains the run's")
    void successConditionFailedRun() {
        JobTask extract = job("extract");
        extract.setSuccessCondition("results.rows_extracted >= 1");
        declare("wf-1", workflow(extract));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        complete("job-extract", "failed");
        tick(engine);
        assertThat(runStep(run, "extract").error()).isEqualTo("job run failed");
    }

    @Test
    @DisplayName("success_condition of a script: same rule, on the results of the managed job's run")
    void successConditionScript() {
        graal.systems.system.ScriptTask verif = named(new graal.systems.system.ScriptTask(), "verif");
        verif.setScript("echo 'GRAAL_RUN_RESULTS {\"ok\": false}'");
        verif.setSuccessCondition("results.ok");
        declare("wf-1", workflow(verif));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        String jobId = WorkflowScriptJobs.jobId("energie-demo", "wf-1", "verif");
        this.results.put(this.lances.getFirst().getId(), Map.of("ok", false));
        complete(jobId, "complete");
        tick(engine);
        assertThat(runStep(run, "verif").status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(runStep(run, "verif").error()).isEqualTo("success_condition false: results.ok = false");
    }

    @Test
    @DisplayName("success_condition of a for_each item: reads item, and only the refused item fails")
    void successConditionFanOut() {
        JobTask each = job("load");
        each.setForEach("[\"eu\", \"us\"]");
        each.setSuccessCondition("results.region == item && results.rows > 0");
        declare("wf-1", workflow(each));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        tick(engine);
        assertThat(this.lances).hasSize(2);
        this.results.put(this.lances.get(0).getId(), Map.of("region", "eu", "rows", 3));
        this.results.put(this.lances.get(1).getId(), Map.of("region", "eu", "rows", 3));
        this.lances.forEach(r -> this.statuses.put(r.getId(), "complete"));
        tick(engine);
        assertThat(runStep(run, "load[0]").status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(runStep(run, "load[1]").status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(runStep(run, "load[1]").error()).isEqualTo("success_condition false: results.region = \"eu\", results.rows = 3");
    }

    @Test
    @DisplayName("ADR 0102 §7: an already launched run whose agent step names a removed provider fails, naming it, without calling anything")
    void providerRemovedInFlight() {
        AgentTask agent = named(new AgentTask(), "fix", "a");
        agent.setProvider("platform_third");
        agent.setPrompt("Fix it");
        agent.setConnectionId("c-1");
        declare("wf-1", workflow(job("a"), agent));
        String run = start("wf-1");
        tick(engine());
        assertThat(this.store.runs.get(run)).isEqualTo("failed");
        assertThat(endMessage(run)).contains("invalid graph").contains("step 'fix': unknown provider 'platform_third' (a2a, llm)");
        assertThat(this.lances).as("no job launched").isEmpty();
        assertThat(this.calls).as("no call").isEmpty();
    }
}

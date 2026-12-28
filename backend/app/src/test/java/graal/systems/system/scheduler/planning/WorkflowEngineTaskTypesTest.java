// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning;

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.LocalReplicaBus;
import graal.systems.system.BashOptions;
import graal.systems.system.Event;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.RunningWorkflowRun;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.WorkflowRunStep;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.port.EventManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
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

import static graal.systems.system.domain.WorkflowDagTest.condition;
import static graal.systems.system.domain.WorkflowDagTest.error;
import static graal.systems.system.domain.WorkflowDagTest.job;
import static graal.systems.system.domain.WorkflowDagTest.script;
import static graal.systems.system.domain.WorkflowDagTest.sub;
import static graal.systems.system.domain.WorkflowDagTest.waitFor;
import static graal.systems.system.domain.WorkflowDagTest.workflow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * The step types carried over from the legacy (2026-10-19) IN the database engine: script (a managed bash job
 * run), wait (without a run), condition (branch skip), error (run failure), sub-workflow (a workflow run
 * advanced by the same engine). Same test bench as {@link WorkflowEngineTest}: in-memory store
 * with the table's guarantees, mocked job manager and repositories.
 */
class WorkflowEngineTaskTypesTest {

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

    private WorkflowEngine engine() {
        return new WorkflowEngine(this.store, this.workflows, this.tenants, this.jobs, this.events, LeaderElection.ALWAYS,
                new LocalReplicaBus(), this.clock::get, this.jobStore, true, Duration.ofSeconds(5), Duration.ofHours(24),
                Duration.ofMinutes(2), 50, "http://localhost:8089");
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

    // ------------------------------------------------------------------ script

    @Test
    @DisplayName("script: a run of a MANAGED bash job (system scope, no identity or secret, script as lines), through the path of a job run, then the rest")
    void scriptLaunchesAManagedJob() {
        declare("wf-1", workflow(script("verif", "set -e\necho ok"), job("b", "verif")));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);

        String jobId = WorkflowScriptJobs.jobId("energie-demo", "wf-1", "verif");
        assertThat(runStep(run, "verif").error()).isNull();
        assertThat(jobsLances()).containsExactly(jobId);
        Job managed = this.managedJobs.get(jobId);
        assertThat(managed.getScope()).isEqualTo("system");
        assertThat(managed.getProjectId()).isEqualTo("project-1");
        assertThat(managed.getIdentityId()).isNull();
        assertThat(managed.getSecrets()).isEmpty();
        assertThat(managed.getOptions()).isInstanceOfSatisfying(BashOptions.class,
                o -> assertThat(o.getLines()).containsExactly("set -e", "echo ok"));
        assertThat(this.lances.getFirst().getInfrastructureId()).isEqualTo("infra-1");

        complete(jobId, "complete");
        tick(engine);
        assertThat(jobsLances()).containsExactly(jobId, "job-b");
        complete("job-b", "complete");
        tick(engine);
        assertThat(this.store.runs.get(run)).isEqualTo("complete");
    }

    @Test
    @DisplayName("failed script: the run fails; rerun, the managed job is REWRITTEN from the current workflow, not duplicated")
    void scriptFailureAndRewrite() {
        Workflow wf = declare("wf-1", workflow(script("verif", "exit 1")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        String jobId = WorkflowScriptJobs.jobId("energie-demo", "wf-1", "verif");
        complete(jobId, "failed");
        tick(engine);
        assertThat(this.store.runs.get("wr-root")).isEqualTo("failed");

        wf.setTasks(List.of(script("verif", "exit 0")));
        this.store.runs.put("wr-root", "running");
        this.store.steps.clear();
        tick(engine);
        assertThat(this.managedJobs).hasSize(1);
        assertThat(((BashOptions) this.managedJobs.get(jobId).getOptions()).getLines()).containsExactly("exit 0");
    }

    @Test
    @DisplayName("script: a USER job with the id of the managed job is never rewritten or launched")
    void scriptDoesNotRewriteAUserJob() {
        declare("wf-1", workflow(script("verif", "echo")));
        start("wf-1");
        String jobId = WorkflowScriptJobs.jobId("energie-demo", "wf-1", "verif");
        Job user = new Job();
        user.setId(jobId);
        user.setProjectId("project-1");
        user.setScope("user");
        this.managedJobs.put(jobId, user);
        WorkflowEngine engine = engine();
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).isEmpty();
        assertThat(this.store.runs.get("wr-root")).isEqualTo("failed");
        assertThat(runStep("wr-root", "verif").error()).contains(jobId + " is not the managed job of this script step");
        assertThat(user.getScope()).isEqualTo("user");
    }

    @Test
    @DisplayName("workflow deletion: the managed jobs of its script steps go with it")
    void scriptForgotten() {
        Workflow wf = declare("wf-1", workflow(script("verif", "echo")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(this.managedJobs).hasSize(1);
        engine.forget(this.tenant, wf).block();
        assertThat(this.managedJobs).isEmpty();
    }

    // ------------------------------------------------------------------ wait

    @Test
    @DisplayName("wait: no run launched, the next step starts only after the due time")
    void waiting() {
        declare("wf-1", workflow(waitFor("pause", 600), job("b", "pause")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(runStep("wr-root", "pause").status()).isEqualTo(WorkflowRunStep.RUNNING);
        later(Duration.ofMinutes(5));
        tick(engine);
        assertThat(jobsLances()).as("5 min out of 10: still waiting, no pod").isEmpty();
        later(Duration.ofMinutes(6));
        tick(engine);
        assertThat(runStep("wr-root", "pause").status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(jobsLances()).containsExactly("job-b");
    }

    @Test
    @DisplayName("wait until a date already past: succeeds at once")
    void waitDatePassed() {
        graal.systems.system.TimeTask until = new graal.systems.system.TimeTask();
        until.setName("pause");
        until.setDepends(List.of());
        until.setUntil(T0.minusSeconds(1));
        declare("wf-1", workflow(until, job("b", "pause")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-b");
    }

    // ------------------------------------------------------------------ condition

    @Test
    @DisplayName("TRUE condition on the results of a run: the branch starts, the other is skipped, the join starts, the run ends complete")
    void trueCondition() {
        declare("wf-1", workflow(job("a"), condition("si", "steps.a.results.rows > 0", "a"),
                condition("sinon", "!(steps.a.results.rows > 0)", "a"), job("charger", "si"), job("alerter", "sinon"),
                job("fin", "charger", "alerter")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        this.lances.stream().filter(r -> r.getJobId().equals("job-a")).forEach(r -> this.results.put(r.getId(), Map.of("rows", 12)));
        complete("job-a", "complete");
        tick(engine);
        assertThat(runStep("wr-root", "si").status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(runStep("wr-root", "sinon").status()).isEqualTo(WorkflowRunStep.SKIPPED);
        tick(engine);
        assertThat(runStep("wr-root", "alerter").status()).isEqualTo(WorkflowRunStep.SKIPPED);
        assertThat(jobsLances()).containsExactly("job-a", "job-charger");
        complete("job-charger", "complete");
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a", "job-charger", "job-fin");
        complete("job-fin", "complete");
        tick(engine);
        assertThat(this.store.runs.get("wr-root")).isEqualTo("complete");
    }

    @Test
    @DisplayName("FALSE condition: everything depending on it is skipped, nothing is launched, the run ends complete")
    void falseCondition() {
        declare("wf-1", workflow(job("a"), condition("si", "steps.a.results.rows > 0", "a"), job("b", "si"), job("c", "b")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        this.lances.forEach(r -> this.results.put(r.getId(), Map.of("rows", 0)));
        complete("job-a", "complete");
        for (int i = 0; i < 4; i++) {
            tick(engine);
        }
        assertThat(jobsLances()).containsExactly("job-a");
        assertThat(runStep("wr-root", "b").status()).isEqualTo(WorkflowRunStep.SKIPPED);
        assertThat(runStep("wr-root", "c").status()).isEqualTo(WorkflowRunStep.SKIPPED);
        assertThat(this.store.runs.get("wr-root")).isEqualTo("complete");
    }

    @Test
    @DisplayName("condition that does not evaluate (not a boolean): the step fails, so does the run, with the reason")
    void conditionInevaluable() {
        declare("wf-1", workflow(job("a"), condition("si", "steps.a.results.mode", "a"), job("b", "si")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        this.lances.forEach(r -> this.results.put(r.getId(), Map.of("mode", "full")));
        complete("job-a", "complete");
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a");
        assertThat(this.store.runs.get("wr-root")).isEqualTo("failed");
        assertThat(endMessage("wr-root")).contains("si").contains("boolean");
    }

    // ------------------------------------------------------------------ error

    @Test
    @DisplayName("error: the run fails with the message, the rest is never launched, no retry")
    void failureError() {
        graal.systems.system.ErrorTask boom = error("stop", "data missing", "a");
        boom.setRetries(3);
        declare("wf-1", workflow(job("a"), boom, job("b", "stop")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        complete("job-a", "complete");
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a");
        assertThat(this.store.runs.get("wr-root")).isEqualTo("failed");
        assertThat(endMessage("wr-root")).contains("stop (data missing)");
        assertThat(this.store.steps.values().stream().filter(s -> s.taskName().equals("stop"))).hasSize(1);
    }

    // ------------------------------------------------------------------ sub-workflow

    @Test
    @DisplayName("sub-workflow: a run of the child (same infrastructure, same launcher, chain of parents), advanced by the engine; the parent waits for its end")
    void subWorkflow() {
        declare("wf-child", workflow(job("e1")));
        declare("wf-1", workflow(sub("child", "wf-child"), job("after", "child")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);

        WorkflowRunStep step = runStep("wr-root", "child");
        assertThat(step.status()).isEqualTo(WorkflowRunStep.RUNNING);
        WorkflowRun child = this.runs.get(step.jobRunId());
        assertThat(child.getWorkflowId()).isEqualTo("wf-child");
        assertThat(child.getInfrastructureId()).isEqualTo("infra-1");
        assertThat(child.getOwner()).isEqualTo("claire");
        assertThat(child.getMetadata().any()).containsEntry(WorkflowEngine.META_CHAIN, "wf-1")
                .containsEntry(WorkflowEngine.META_PARENT_RUN, "wr-root");

        tick(engine); // the engine also advances the child: e1 starts
        assertThat(jobsLances()).containsExactly("job-e1");
        assertThat(this.store.runs.get(child.getId())).isEqualTo("running");
        complete("job-e1", "complete");
        tick(engine); // the child ends up complete
        tick(engine); // the parent sees it, and launches the next one
        assertThat(this.store.runs.get(child.getId())).isEqualTo("complete");
        assertThat(runStep("wr-root", "child").status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(jobsLances()).containsExactly("job-e1", "job-after");
    }

    @Test
    @DisplayName("failed sub-workflow: the parent fails")
    void failedSubWorkflow() {
        declare("wf-child", workflow(job("e1")));
        declare("wf-1", workflow(sub("child", "wf-child"), job("after", "child")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        tick(engine);
        complete("job-e1", "failed");
        for (int i = 0; i < 3; i++) {
            tick(engine);
        }
        assertThat(this.store.runs.get("wr-root")).isEqualTo("failed");
        assertThat(jobsLances()).containsExactly("job-e1");
    }

    @Test
    @DisplayName("CYCLE at execution (a → b → a, written afterwards): the second level is never launched, the run fails")
    void cycleRefuseALExecution() {
        declare("wf-a", workflow(sub("vers-b", "wf-b")));
        declare("wf-b", workflow(sub("vers-a", "wf-a")));
        start("wf-a");
        WorkflowEngine engine = engine();
        for (int i = 0; i < 5; i++) {
            tick(engine);
        }
        assertThat(this.runs.values().stream().filter(r -> r.getWorkflowId().equals("wf-a"))).as("no second run of wf-a").hasSize(1);
        WorkflowRunStep toA = this.store.steps.values().stream().filter(s -> s.taskName().equals("vers-a")).findFirst().orElseThrow();
        assertThat(toA.status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(toA.error()).contains("cycle");
        assertThat(this.store.runs.get("wr-root")).isEqualTo("failed");
    }

    @Test
    @DisplayName("sub-workflow of ANOTHER project: never launched as system")
    void subWorkflowOtherProject() {
        Workflow elsewhere = declare("wf-elsewhere", workflow(job("e1")));
        elsewhere.setProjectId("project-q");
        declare("wf-1", workflow(sub("child", "wf-elsewhere")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        tick(engine);
        assertThat(this.runs).hasSize(1);
        assertThat(this.store.runs.get("wr-root")).isEqualTo("failed");
    }

    @Test
    @DisplayName("stopping the parent: the child's run is stopped (killed) and its running steps killed")
    void stopKillsTheChild() {
        declare("wf-child", workflow(job("e1")));
        Workflow parent = declare("wf-1", workflow(sub("child", "wf-child")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        tick(engine);
        String child = runStep("wr-root", "child").jobRunId();
        assertThat(jobsLances()).containsExactly("job-e1");
        this.store.runs.put("wr-root", "killed");
        engine.stop(this.tenant, parent, "wr-root").block();
        assertThat(this.store.runs.get(child)).isEqualTo("killed");
        assertThat(this.statuses.values()).containsOnly("killed");
        assertThat(runStep("wr-root", "child").error()).isEqualTo("stopped with its workflow run");
    }

    @Test
    @DisplayName("stopping the parent: a step of the child that could not be stopped is said by the parent too, and does not spare the others")
    void aStepOfTheChildThatCouldNotBeStoppedIsSaidByTheParent() {
        declare("wf-child", workflow(job("e1"), job("e2")));
        Workflow parent = declare("wf-1", workflow(sub("child", "wf-child")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        tick(engine);
        String child = runStep("wr-root", "child").jobRunId();
        assertThat(jobsLances()).containsExactlyInAnyOrder("job-e1", "job-e2");
        Mockito.when(this.jobs.updateRun(any(), any(Job.class), any(), any())).thenAnswer(inv -> {
            JobRun next = inv.getArgument(3);
            if (inv.<Job>getArgument(1).getId().equals("job-e1")) {
                return Mono.error(StandardErrorCodes.RUN_NOT_STOPPED.badGateway(next.getId(), "http_403"));
            }
            this.statuses.put(next.getId(), next.getStatus());
            return Mono.just(next);
        });

        this.store.runs.put("wr-root", "killed");
        engine.stop(this.tenant, parent, "wr-root").block();

        String mayStillRun = "its workflow run was stopped, but its own run could not be: it may still be running";
        assertThat(runStep(child, "e1").error()).isEqualTo(mayStillRun);
        assertThat(runStep(child, "e2").error()).isEqualTo("stopped with its workflow run");
        assertThat(this.statuses.values()).containsOnly("killed").hasSize(1);
        assertThat(runStep("wr-root", "child").error()).isEqualTo(mayStillRun);
    }
}

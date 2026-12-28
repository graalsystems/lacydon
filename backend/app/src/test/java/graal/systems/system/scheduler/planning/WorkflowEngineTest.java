// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning;

import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.LocalReplicaBus;
import graal.systems.system.Event;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.JobTask;
import graal.systems.system.RunAttempt;
import graal.systems.system.RunningWorkflowRun;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.WorkflowRunStep;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.port.EventManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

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
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * The workflow engine IN THE DATABASE (2026-10-10, registry F3.7/F3.9), against an in-memory store with the
 * table's guarantees ({@link InMemoryWorkflowRunSteps}) and a mocked job manager. The
 * properties proven: the order of dependent steps, the stop of the rest on failure, resume per
 * step, RESUMPTION after restart (a new engine on the same database continues without rerunning anything),
 * and ONE single execution when two engines tick at the same time on the same database.
 */
class WorkflowEngineTest {

    private static final Instant T0 = Instant.parse("2026-10-10T08:00:00Z");

    private final AtomicReference<Instant> clock = new AtomicReference<>(T0);
    private final InMemoryWorkflowRunSteps store = new InMemoryWorkflowRunSteps();
    private final Tenant tenant = new Tenant();
    private JobManagerInputPort jobs;
    private WorkflowRepositoryAdapter workflows;
    private TenantRegistryAdapter tenants;
    private EventManagerInputPort events;
    /** jobRunId → status returned by reading the run (the RunEventWatcher, in reality). */
    private final Map<String, String> statuses = new ConcurrentHashMap<>();
    /** The job runs created, in order. */
    private final List<JobRun> lances = new CopyOnWriteArrayList<>();
    private final List<Event> emitted = new CopyOnWriteArrayList<>();
    private final AtomicInteger sequence = new AtomicInteger();
    private Workflow workflow;
    private WorkflowRun run;

    @BeforeEach
    void before() {
        this.tenant.setId("energie-demo");
        this.jobs = Mockito.mock(JobManagerInputPort.class);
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
        // The jobs of the workflow's project, except "job-elsewhere", which lives in another project.
        Mockito.when(this.jobs.findJobByJobId(any(), anyString())).thenAnswer(inv -> {
            Job job = new Job();
            job.setId(inv.getArgument(1));
            job.setProjectId("job-elsewhere".equals(inv.getArgument(1)) ? "project-q" : "project-1");
            return Mono.just(job);
        });
        Mockito.when(this.jobs.findRunByJobIdAndRunId(any(), anyString(), anyString())).thenAnswer(inv -> {
            JobRun found = new JobRun();
            found.setId(inv.getArgument(2));
            found.setStatus(this.statuses.getOrDefault((String) inv.getArgument(2), "running"));
            return Mono.just(found);
        });
        Mockito.when(this.jobs.updateRun(any(), any(Job.class), any(), any())).thenAnswer(inv -> {
            JobRun next = inv.getArgument(3);
            this.statuses.put(next.getId(), next.getStatus());
            return Mono.just(next);
        });
        Mockito.when(this.events.createEventForObjectTypeAndId(any(), any())).thenAnswer(inv -> {
            this.emitted.add(inv.getArgument(1));
            return Mono.just(inv.getArgument(1));
        });
    }

    private WorkflowEngine engine() {
        return new WorkflowEngine(this.store, this.workflows, this.tenants, this.jobs, this.events, LeaderElection.ALWAYS,
                new LocalReplicaBus(), this.clock::get, true, Duration.ofSeconds(5), Duration.ofHours(24),
                Duration.ofMinutes(2), 50, "http://localhost:8089");
    }

    private void given(Workflow wf) {
        this.workflow = wf;
        wf.setId("wf-1");
        wf.setProjectId("project-1");
        this.run = new WorkflowRun();
        this.run.setId("wr-1");
        this.run.setWorkflowId("wf-1");
        this.run.setName("wf");
        this.run.setInfrastructureId("infra-1");
        this.run.setProjectId("project-1");
        this.run.setStatus("running");
        this.run.setCreated(T0);
        Mockito.when(this.workflows.findWorkflowById(any(), Mockito.eq("wf-1"))).thenReturn(Mono.just(wf));
        Mockito.when(this.workflows.findRunByWorkflowIdAndRunId(any(), Mockito.eq("wf-1"), Mockito.eq("wr-1"))).thenReturn(Mono.just(this.run));
        this.store.accept(new RunningWorkflowRun("energie-demo", "wf-1", "wr-1", "infra-1", T0));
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

    private List<String> ends() {
        return this.emitted.stream().filter(e -> e.getMetadata().any().get("step") == null).map(Event::getType).toList();
    }

    @Test
    @DisplayName("two chained steps: b waits for the END of a, then the run ends complete, only once")
    void twoSteps() {
        given(workflow(job("a"), job("b", "a")));
        WorkflowEngine engine = engine();

        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a");
        tick(engine);
        assertThat(jobsLances()).as("a is not finished: b is not launched").containsExactly("job-a");

        complete("job-a", "complete");
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a", "job-b");
        assertThat(this.lances.get(1).getName()).isEqualTo("wf/b");
        assertThat(this.lances.get(1).getInfrastructureId()).isEqualTo("infra-1");
        // 2026-10-26: the step run carries its workflow AND its workflow run — dimensions of its billed usage.
        assertThat(this.lances.get(1).getMetadata().any())
                .containsEntry(WorkflowEngine.META_WORKFLOW, "wf-1")
                .containsEntry(WorkflowEngine.META_WORKFLOW_RUN, "wr-1");
        assertThat(WorkflowEngine.META_WORKFLOW).as("the key that RunUsage reads (domain)").isEqualTo("graal.systems/workflow");
        assertThat(WorkflowEngine.META_WORKFLOW_RUN).isEqualTo("graal.systems/workflow-run");

        complete("job-b", "complete");
        tick(engine);
        tick(engine);
        assertThat(this.store.runs.get("wr-1")).isEqualTo("complete");
        assertThat(ends()).containsExactly("started", "complete");
    }

    @Test
    @DisplayName("metrics: one tick measured per leader pass; steps launched, succeeded, failed — with no run or tenant tag")
    void metrics() {
        given(workflow(job("a"), job("b", "a")));
        WorkflowEngine engine = engine();
        io.micrometer.core.instrument.simple.SimpleMeterRegistry registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        engine.setMeterRegistry(registry);

        tick(engine);
        complete("job-a", "complete");
        tick(engine);
        complete("job-b", "failed");
        tick(engine);

        assertThat(registry.get("graal.workflow.ticks").tag("outcome", "ok").timer().count()).isEqualTo(3);
        assertThat(registry.get("graal.workflow.steps").tag("outcome", "launched").counter().count()).isEqualTo(2);
        assertThat(registry.get("graal.workflow.steps").tag("outcome", "succeeded").counter().count()).isEqualTo(1);
        assertThat(registry.get("graal.workflow.steps").tag("outcome", "failed").counter().count()).isEqualTo(1);
        assertThat(registry.getMeters()).allSatisfy(m -> assertThat(m.getId().getTags())
                .extracting(t -> t.getKey()).containsExactly("outcome"));
    }

    @Test
    @DisplayName("a failure STOPS the rest: b is never launched, the run ends failed and the failed event is sent (alerts)")
    void failureStopsTheRest() {
        given(workflow(job("a"), job("b", "a")));
        WorkflowEngine engine = engine();
        tick(engine);
        complete("job-a", "failed");
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a");
        assertThat(this.store.runs.get("wr-1")).isEqualTo("failed");
        assertThat(ends()).containsExactly("started", "failed");
    }

    @Test
    @DisplayName("retry per step: a fails, is rerun AFTER its delay with GRAAL_ATTEMPT=2, succeeds, then b")
    void retryByStep() {
        JobTask a = job("a");
        a.setRetries(1);
        a.setRetryDelaySeconds(30);
        given(workflow(a, job("b", "a")));
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(RunAttempt.attempt(this.lances.getFirst())).contains(1);
        assertThat(RunAttempt.workflowRun(this.lances.getFirst())).contains("wr-1");
        complete("job-a", "failed");
        tick(engine);
        assertThat(jobsLances()).as("the retry delay has not elapsed").containsExactly("job-a");

        later(Duration.ofSeconds(31));
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a", "job-a");
        assertThat(RunAttempt.attempt(this.lances.get(1))).contains(2);
        assertThat(this.lances.get(1).getName()).isEqualTo("wf/a#2");

        this.statuses.put(this.lances.get(1).getId(), "complete");
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a", "job-a", "job-b");
        assertThat(this.store.runs.get("wr-1")).isEqualTo("running");
    }

    @Test
    @DisplayName("retries exhausted: retries=1 and two failures → failed, no third attempt")
    void retriesExhausted() {
        JobTask a = job("a");
        a.setRetries(1);
        a.setRetryDelaySeconds(0);
        given(workflow(a));
        WorkflowEngine engine = engine();
        tick(engine);
        complete("job-a", "failed");
        tick(engine);
        complete("job-a", "failed");
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a", "job-a");
        assertThat(this.store.runs.get("wr-1")).isEqualTo("failed");
    }

    @Test
    @DisplayName("RESTART: a new engine on the same database resumes the run — a is not rerun, b starts, the run ends complete")
    void resumeAfterRestart() {
        given(workflow(job("a"), job("b", "a")));
        WorkflowEngine beforeValue = engine();
        tick(beforeValue);
        assertThat(jobsLances()).containsExactly("job-a");
        beforeValue.stop(); // the replica dies; only the database remains

        complete("job-a", "complete");
        WorkflowEngine after = engine();
        tick(after);
        assertThat(jobsLances()).containsExactly("job-a", "job-b");
        complete("job-b", "complete");
        tick(after);
        assertThat(this.store.runs.get("wr-1")).isEqualTo("complete");
    }

    @Test
    @DisplayName("TWO REPLICAS that both believe they are leader and tick at the same time: each step is launched only once, a single end emitted")
    void twoReplicasOneExecution() {
        given(workflow(job("a"), job("b"), job("c", "a", "b")));
        WorkflowEngine un = engine();
        WorkflowEngine two = engine();
        for (int i = 0; i < 6; i++) {
            Flux.merge(un.tick(this.clock.get()).subscribeOn(Schedulers.parallel()),
                    two.tick(this.clock.get()).subscribeOn(Schedulers.parallel())).blockLast(Duration.ofSeconds(10));
            this.lances.forEach(r -> this.statuses.put(r.getId(), "complete"));
        }
        assertThat(jobsLances()).containsExactlyInAnyOrder("job-a", "job-b", "job-c");
        assertThat(this.store.runs.get("wr-1")).isEqualTo("complete");
        assertThat(ends().stream().filter("complete"::equals)).hasSize(1);
    }

    @Test
    @DisplayName("an attempt reserved with no run recorded (died between reservation and launch) is lost after 2 min: counted as failed, never doubled")
    void lostAttempt() {
        JobTask a = job("a");
        a.setRetries(1);
        a.setRetryDelaySeconds(0);
        given(workflow(a));
        this.store.reserve(new WorkflowRunStep("wr-1", "energie-demo", "a", 1, "job-a", null, WorkflowRunStep.STARTING, null, T0, T0)).block();
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(jobsLances()).as("less than 2 min: the attempt may still be launching").isEmpty();
        later(Duration.ofMinutes(3));
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).as("attempt 1 is lost, attempt 2 starts").containsExactly("job-a");
        assertThat(RunAttempt.attempt(this.lances.getFirst())).contains(2);
    }

    @Test
    @DisplayName("a step pointing to a job of ANOTHER project is never launched as system: the run ends failed")
    void jobOfAnotherProjectNeverLaunched() {
        given(workflow(job("elsewhere")));
        WorkflowEngine engine = engine();
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).isEmpty();
        assertThat(this.store.runs.get("wr-1")).isEqualTo("failed");
    }

    @Test
    @DisplayName("a step that could not start says why when the API wrote the reason, and hides any other failure")
    void launchFailureMessage() {
        given(workflow(job("raw"), job("silent"), job("refused"), job("elsewhere")));
        InternalException refusal = StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id");
        Mockito.when(this.jobs.createRunForJob(any(), Mockito.eq("job-raw"), any()))
                .thenReturn(Mono.error(new IllegalStateException("Connection refused: db.internal/10.0.0.7:5432")));
        Mockito.when(this.jobs.createRunForJob(any(), Mockito.eq("job-silent"), any()))
                .thenReturn(Mono.error(new NullPointerException()));
        Mockito.when(this.jobs.createRunForJob(any(), Mockito.eq("job-refused"), any())).thenReturn(Mono.error(refusal));

        tick(engine());

        assertThat(this.store.steps.values())
                .extracting(WorkflowRunStep::taskName, WorkflowRunStep::error)
                .containsExactlyInAnyOrder(
                        tuple("raw", "The launch failed for a reason internal to the platform"),
                        tuple("silent", "The launch failed for a reason internal to the platform"),
                        tuple("refused", refusal.getMessage()),
                        tuple("elsewhere", "job job-elsewhere outside project project-1"));
    }

    @Test
    @DisplayName("stop: the RUNNING steps are killed, and a run that is no longer running no longer advances")
    void halt() {
        given(workflow(job("a"), job("b")));
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(jobsLances()).containsExactlyInAnyOrder("job-a", "job-b");
        engine.stop(this.tenant, "wr-1").block();
        assertThat(this.statuses.values()).containsOnly("killed");
        assertThat(this.store.steps.values()).extracting(WorkflowRunStep::status).as("the killed steps do not stay running")
                .containsOnly(WorkflowRunStep.FAILED);
        assertThat(this.store.steps.values()).extracting(WorkflowRunStep::error).containsOnly("stopped with its workflow run");
        this.store.runs.put("wr-1", "killed");
        tick(engine);
        assertThat(jobsLances()).hasSize(2);
    }

    @Test
    @DisplayName("a replica that is not the leader does nothing")
    void notLeader() {
        given(workflow(job("a")));
        LeaderElection never = new LeaderElection() {
            @Override
            public boolean isLeader() {
                return false;
            }

            @Override
            public Flux<Boolean> leadership() {
                return Flux.just(false);
            }
        };
        WorkflowEngine engine = new WorkflowEngine(this.store, this.workflows, this.tenants, this.jobs, this.events, never,
                new LocalReplicaBus(), this.clock::get, true, Duration.ofSeconds(5), Duration.ofHours(24),
                Duration.ofMinutes(2), 50, "http://localhost:8089");
        tick(engine);
        assertThat(jobsLances()).isEmpty();
    }

    @Test
    @DisplayName("workflow timeout exceeded: the running steps are killed and the run ends failed")
    void timeoutExceeded() {
        given(workflow(job("a")));
        WorkflowEngine engine = engine();
        tick(engine);
        later(Duration.ofHours(25));
        tick(engine);
        assertThat(this.store.runs.get("wr-1")).isEqualTo("failed");
        assertThat(this.statuses.values()).containsOnly("killed");
    }

    // ---- Lot L2 (2026-10-21): workflow semantics ----

    private static JobTask rule(JobTask task, String rule) {
        task.setTriggerRule(rule);
        return task;
    }

    private WorkflowRunStep step(String name) {
        return this.store.steps.values().stream().filter(x -> x.taskName().equals(name))
                .max(java.util.Comparator.comparingInt(WorkflowRunStep::attempt)).orElse(null);
    }

    @Test
    @DisplayName("all_done: the cleanup task runs AFTER a failure, and the run ends failed even if it succeeds")
    void allDoneAfterFailure() {
        given(workflow(job("a"), rule(job("cleanup", "a"), "all_done")));
        WorkflowEngine engine = engine();
        tick(engine);
        complete("job-a", "failed");
        tick(engine);
        assertThat(jobsLances()).as("cleanup is launched despite the failure of a").containsExactly("job-a", "job-cleanup");
        complete("job-cleanup", "complete");
        tick(engine);
        tick(engine);
        assertThat(step("cleanup").status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(this.store.runs.get("wr-1")).as("a step failed: the run has failed").isEqualTo("failed");
        assertThat(ends()).containsExactly("started", "failed");
    }

    @Test
    @DisplayName("all_done: also launched when everything succeeds, and the run ends complete")
    void allDoneWhenAllSucceed() {
        given(workflow(job("a"), rule(job("cleanup", "a"), "all_done")));
        WorkflowEngine engine = engine();
        tick(engine);
        complete("job-a", "complete");
        tick(engine);
        complete("job-cleanup", "complete");
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a", "job-cleanup");
        assertThat(this.store.runs.get("wr-1")).isEqualTo("complete");
    }

    @Test
    @DisplayName("one_failed: the alert is sent only if a dependency failed; otherwise it is skipped")
    void oneFailed() {
        given(workflow(job("a"), rule(job("alert", "a"), "one_failed")));
        WorkflowEngine engine = engine();
        tick(engine);
        complete("job-a", "failed");
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a", "job-alert");
        complete("job-alert", "complete");
        tick(engine);
        tick(engine);
        assertThat(this.store.runs.get("wr-1")).isEqualTo("failed");
    }

    @Test
    @DisplayName("one_failed: skipped when everything succeeds, the run ends complete")
    void oneFailedSkippedWhenAllSucceed() {
        given(workflow(job("a"), rule(job("alert", "a"), "one_failed")));
        WorkflowEngine engine = engine();
        tick(engine);
        complete("job-a", "complete");
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a");
        assertThat(step("alert").status()).isEqualTo(WorkflowRunStep.SKIPPED);
        assertThat(this.store.runs.get("wr-1")).isEqualTo("complete");
    }

    @Test
    @DisplayName("all_success (default) in a graph that has a rule: what follows a failure is skipped, not launched")
    void allSuccessSkippedAfterFailure() {
        given(workflow(job("a"), job("b", "a"), rule(job("cleanup", "b"), "all_done")));
        WorkflowEngine engine = engine();
        tick(engine);
        complete("job-a", "failed");
        tick(engine);
        assertThat(step("b").status()).isEqualTo(WorkflowRunStep.SKIPPED);
        assertThat(jobsLances()).as("b never launched, cleanup launched in the same tick").containsExactly("job-a", "job-cleanup");
        complete("job-cleanup", "complete");
        tick(engine);
        tick(engine);
        assertThat(this.store.runs.get("wr-1")).isEqualTo("failed");
    }

    // ---- failure_policy (2026-12-11) ----

    private static Workflow downstream(Workflow wf) {
        wf.setFailurePolicy(Workflow.FAILURE_POLICY_DOWNSTREAM);
        return wf;
    }

    @Test
    @DisplayName("failure_policy=stop (default): a failure on one branch prevents the other branch from continuing")
    void stopHaltsIndependentBranches() {
        given(workflow(job("a"), job("b"), job("c", "b"), rule(job("n", "a"), "all_done")));
        WorkflowEngine engine = engine();
        tick(engine);
        complete("job-a", "failed");
        complete("job-b", "complete");
        tick(engine);
        tick(engine);
        assertThat(step("c").status()).as("c does not depend on a, but the run has failed").isEqualTo(WorkflowRunStep.SKIPPED);
        assertThat(jobsLances()).doesNotContain("job-c");
    }

    @Test
    @DisplayName("failure_policy=downstream: the independent branch continues, the downstream of the failure is skipped, the run ends failed")
    void downstreamSkipsOnlyDownstream() {
        given(downstream(workflow(job("a"), job("b"), job("c", "b"), job("x", "a"), job("y", "x"), rule(job("n", "a"), "all_done"))));
        WorkflowEngine engine = engine();
        tick(engine);
        complete("job-a", "failed");
        complete("job-b", "complete");
        tick(engine);
        assertThat(jobsLances()).as("c (branch of b) and n (all_done) are launched").contains("job-c", "job-n");
        assertThat(step("x").status()).isEqualTo(WorkflowRunStep.SKIPPED);
        assertThat(step("x").error()).isEqualTo(WorkflowEngine.BLOCKED_BY_FAILURE);
        tick(engine);
        assertThat(step("y").status()).as("the downstream of the downstream too").isEqualTo(WorkflowRunStep.SKIPPED);
        complete("job-c", "complete");
        complete("job-n", "complete");
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).doesNotContain("job-x", "job-y");
        assertThat(this.store.runs.get("wr-1")).as("a step failed: the run stays failed").isEqualTo("failed");
    }

    @Test
    @DisplayName("failure_policy=downstream without any trigger rule: the independent branches go to the end")
    void downstreamWithoutRule() {
        given(downstream(workflow(job("a"), job("b"), job("c", "b"), job("x", "a"))));
        WorkflowEngine engine = engine();
        tick(engine);
        complete("job-a", "failed");
        complete("job-b", "complete");
        tick(engine);
        assertThat(jobsLances()).contains("job-c").doesNotContain("job-x");
        complete("job-c", "complete");
        tick(engine);
        tick(engine);
        assertThat(step("c").status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(this.store.runs.get("wr-1")).isEqualTo("failed");
    }

    @Test
    @DisplayName("failure_policy=downstream: a step behind an all_done condition that passes is not skipped")
    void downstreamBehindAnAllDoneGate() {
        given(downstream(workflow(job("a"), job("b"), rule(job("gate", "a", "b"), "all_done"), job("dbt", "gate"))));
        WorkflowEngine engine = engine();
        tick(engine);
        complete("job-a", "failed");
        complete("job-b", "complete");
        tick(engine);
        complete("job-gate", "complete");
        tick(engine);
        assertThat(jobsLances()).as("dbt depends only on the gate, which succeeded").contains("job-dbt");
    }

    @Test
    @DisplayName("without a trigger rule, the previous behavior is unchanged: a failure stops the rest")
    void withoutRuleUnchanged() {
        given(workflow(job("a"), job("b", "a"), job("c", "b")));
        WorkflowEngine engine = engine();
        tick(engine);
        complete("job-a", "failed");
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a");
        assertThat(step("b")).isNull();
        assertThat(this.store.runs.get("wr-1")).isEqualTo("failed");
    }

    @Test
    @DisplayName("timeout_seconds: the step that runs too long is KILLED and marked failed with the reason; a step within time is left alone")
    void timeoutKillsTheStep() {
        JobTask a = job("a");
        a.setTimeoutSeconds(60);
        given(workflow(a, job("b", "a")));
        WorkflowEngine engine = engine();
        tick(engine);
        later(Duration.ofSeconds(30));
        tick(engine);
        assertThat(this.statuses.values()).as("30 s < 60 s: nothing is killed").doesNotContain("killed");
        later(Duration.ofSeconds(45));
        tick(engine);
        assertThat(this.statuses.values()).containsOnly("killed");
        assertThat(step("a").status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(step("a").error()).isEqualTo("timeout: step exceeded 60 s (attempt 1), run killed");
        tick(engine);
        assertThat(jobsLances()).as("b is not launched: the failure stops the rest").containsExactly("job-a");
        assertThat(this.store.runs.get("wr-1")).isEqualTo("failed");
    }

    @Test
    @DisplayName("a step whose run could not be stopped says that it may still be running, after its timeout as after the stop of its workflow run")
    void aStepThatCouldNotBeStoppedSaysSo() {
        JobTask b = job("b");
        b.setTimeoutSeconds(60);
        given(workflow(job("a"), b));
        Mockito.when(this.jobs.updateRun(any(), any(Job.class), any(), any()))
                .thenReturn(Mono.error(StandardErrorCodes.RUN_NOT_STOPPED.badGateway("r", "http_403")));
        WorkflowEngine engine = engine();
        tick(engine);
        later(Duration.ofSeconds(90));
        tick(engine);
        assertThat(step("b").status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(step("b").error()).isEqualTo("timeout: step exceeded 60 s (attempt 1), its run could not be stopped and may still be running");

        engine.stop(this.tenant, "wr-1").block();
        assertThat(step("a").status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(step("a").error()).isEqualTo("its workflow run was stopped, but its own run could not be: it may still be running");
    }

    @Test
    @DisplayName("timeout_seconds: a retry (retries) starts again with a new timeout")
    void timeoutThenRetry() {
        JobTask a = job("a");
        a.setTimeoutSeconds(60);
        a.setRetries(1);
        a.setRetryDelaySeconds(0);
        given(workflow(a));
        WorkflowEngine engine = engine();
        tick(engine);
        later(Duration.ofSeconds(90));
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a", "job-a");
        assertThat(RunAttempt.attempt(this.lances.get(1))).contains(2);
    }

    @Test
    @DisplayName("parameters: the run's take precedence over the step's, as JSON in the GRAAL_WORKFLOW_PARAMETERS metadata")
    void params() {
        JobTask a = job("a");
        a.setParameters(List.of("env=dev", "size=10"));
        given(workflow(a, job("b", "a")));
        this.run.setParameters(List.of("env=prod", "date=2026-10-21"));
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(RunAttempt.parameters(this.lances.getFirst()))
                .contains("{\"env\":\"prod\",\"size\":\"10\",\"date\":\"2026-10-21\"}");
        complete("job-a", "complete");
        tick(engine);
        assertThat(RunAttempt.parameters(this.lances.get(1))).as("step b also receives the run's")
                .contains("{\"env\":\"prod\",\"date\":\"2026-10-21\"}");
    }

    @Test
    @DisplayName("without parameters, no metadata is set")
    void withoutParameter() {
        given(workflow(job("a")));
        tick(engine());
        assertThat(RunAttempt.parameters(this.lances.getFirst())).isEmpty();
    }
}

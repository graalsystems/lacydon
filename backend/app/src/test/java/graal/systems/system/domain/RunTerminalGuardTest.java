package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.Usage;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.BashOptions;
import graal.systems.system.Event;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.adapter.EventRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.NotificationRepositoryAdapter;
import graal.systems.system.adapter.UsageRepositoryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.port.LineageManagerInputPort;
import graal.systems.system.port.LowCodePreviewManagerInputPort;
import graal.systems.system.port.NotificationManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;

/**
 * The transition guard of {@code EventManager.createEvent} (ADR 0085, lot E1): a FINISHED run is not
 * rewritten — for ALL runs (Kubernetes watcher, SQL, edge device, workflow). The counterpart: the
 * {@code RunEventWatcher} sequence ({@code prestop} then {@code complete}, at the SAME terminal status)
 * still passes, the second event carries usage, results and notifications.
 */
class RunTerminalGuardTest {

    static final Instant NOW = Instant.parse("2026-10-19T10:00:00Z");

    EventRepositoryAdapter events;
    JobRepositoryAdapter jobs;
    WorkflowRepositoryAdapter workflows;
    UsageRepositoryAdapter usages;
    NotificationRepositoryAdapter notifications;
    EventManager manager;
    NotificationManagerInputPort destinations;
    graal.systems.system.port.TriggerManagerInputPort triggers;
    Tenant tenant;
    Job job;
    /** What the database holds of the run (status, finished or not), like the conditional UPDATE of transitionRun. */
    String stored;
    boolean finished;
    final java.util.List<Boolean> transitions = new java.util.ArrayList<>();
    /** The results of each write of the run (transitionRun): the status and they go together. */
    final java.util.List<Object> storedResults = new java.util.ArrayList<>();

    @BeforeEach
    void setUp() {
        this.events = Mockito.mock(EventRepositoryAdapter.class);
        this.jobs = Mockito.mock(JobRepositoryAdapter.class);
        this.workflows = Mockito.mock(WorkflowRepositoryAdapter.class);
        this.usages = Mockito.mock(UsageRepositoryAdapter.class);
        this.notifications = Mockito.mock(NotificationRepositoryAdapter.class);
        RbacService rbac = Mockito.mock(RbacService.class);
        Mockito.when(rbac.isPlatformAdministrator()).thenReturn(Mono.just(true));
        LowCodePreviewManagerInputPort previews = Mockito.mock(LowCodePreviewManagerInputPort.class);
        Mockito.when(previews.completePreview(any(), any(), any(), any())).thenReturn(Mono.empty());
        this.destinations = Mockito.mock(NotificationManagerInputPort.class);
        this.manager = new EventManager(() -> NOW, this.events, this.jobs, this.workflows, this.destinations,
                this.usages, this.notifications, rbac,
                Mockito.mock(LineageManagerInputPort.class), previews,
                Mockito.mock(graal.systems.system.port.RunRetentionManagerInputPort.class));
        Mockito.when(this.events.createUniqueEventForObjectTypeAndId(any(), any())).thenAnswer(call -> Mono.just(call.getArgument(1)));
        Mockito.when(this.usages.createUsages(any(), anyList())).thenReturn(Mono.just(List.<Usage>of()));
        Mockito.when(this.notifications.completeJobRun(any(), any(), any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.notifications.failedJobRun(any(), any(), any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.notifications.startedJobRun(any(), any(), any(), any())).thenReturn(Mono.empty());
        this.tenant = new Tenant();
        this.tenant.setId("tenant-a");
        this.job = new Job();
        this.job.setId("job-1");
        this.job.setProjectId("project-1");
        BashOptions options = new BashOptions();
        options.setInstanceType("small");
        this.job.setOptions(options);
        Mockito.when(this.jobs.findJobByJobId(this.tenant, "job-1")).thenReturn(Mono.just(this.job));
        Mockito.when(this.jobs.updateRun(any(), any(), any())).thenAnswer(call -> Mono.just(call.getArgument(2)));
        this.job.setNotifications(new graal.systems.system.Notifications());
        this.triggers = Mockito.mock(graal.systems.system.port.TriggerManagerInputPort.class);
        Mockito.when(this.triggers.onRunFinished(any(), any(), any(), any(), any(), Mockito.anyInt())).thenReturn(Mono.empty());
        this.manager.setTriggerManagerInputPort(this.triggers);
        // The UPDATE … WHERE finished_at IS NULL AND (non-terminal status OR same status)
        // of R2dbcJobRepositoryAdapterImpl.
        Mockito.when(this.jobs.transitionRun(any(), any(), any(), Mockito.anyBoolean())).thenAnswer(call -> {
            JobRun run = call.getArgument(2);
            boolean finishing = call.getArgument(3);
            boolean written = !this.finished && (!graal.systems.system.RunStatuses.isTerminal(this.stored)
                    || this.stored.equalsIgnoreCase(run.getStatus()));
            if (written) {
                this.stored = run.getStatus();
                this.finished = finishing;
                this.storedResults.add(run.getMetadata() == null ? null : run.getMetadata().any().get("results"));
            }
            this.transitions.add(written);
            return Mono.just(written);
        });
    }

    private JobRun run(String status) {
        JobRun run = new JobRun();
        run.setId("run-1");
        run.setJobId("job-1");
        run.setInfrastructureId("infra-1");
        run.setStatus(status);
        run.setCreated(NOW.minusSeconds(120));
        // Started (started event): without a known start, the end bills nothing (2026-10-26).
        run.setStartedAt(NOW.minusSeconds(60));
        this.stored = status;
        this.finished = graal.systems.system.RunStatuses.isTerminal(status);
        Mockito.when(this.jobs.findRunByJobIdAndRunId(this.tenant, "job-1", "run-1")).thenReturn(Mono.just(run));
        return run;
    }

    private Event event(String type, String status) {
        Event event = new Event();
        event.setTenantId("tenant-a");
        event.setObjectType("run");
        event.setObjectId("run-1");
        event.setType(type);
        event.setAt(NOW);
        Metadata metadata = new Metadata();
        metadata.set("job_id", "job-1");
        metadata.set("project_id", "project-1");
        metadata.set("status", status);
        event.setMetadata(metadata);
        return event;
    }

    private Event send(Event event) {
        return SystemAuthentications.runAsSystem(this.manager.createEventForObjectTypeAndId(this.tenant, event), "tenant-a", null).block();
    }

    @ParameterizedTest(name = "{0} → {1}: rewritten = {2}")
    @CsvSource({"complete,running,true", "failed,complete,true", "killed,running,true", "killed,failed,true",
            "complete,complete,false", "Failed,failed,false", "running,complete,false", "pending,running,false", "unknown,failed,false"})
    @DisplayName("rewritesTerminal: only a terminal status that WOULD CHANGE is refused")
    void table(String current, String next, boolean rewrites) {
        assertThat(EventManager.rewritesTerminal(current, next)).isEqualTo(rewrites);
    }

    @Test
    @DisplayName("a killed run that receives 'running' (a device replaying) stays killed: no write, no notification")
    void aKilledRunIsNotResurrected() {
        JobRun run = run("killed");

        Event created = send(event("started", "running"));

        assertThat(created).as("the event stays in the timeline").isNotNull();
        assertThat(run.getStatus()).isEqualTo("killed");
        Mockito.verify(this.jobs, Mockito.never()).transitionRun(any(), any(), any(), Mockito.anyBoolean());
        Mockito.verify(this.notifications, Mockito.never()).startedJobRun(any(), any(), any(), any());
    }

    @Test
    @DisplayName("a complete run that receives 'failed' stays complete: no duplicate usage or notification")
    void aCompleteRunStaysComplete() {
        run("complete");
        send(event("failed", "failed"));
        Mockito.verify(this.jobs, Mockito.never()).transitionRun(any(), any(), any(), Mockito.anyBoolean());
        Mockito.verify(this.usages, Mockito.never()).createUsages(any(), anyList());
        Mockito.verify(this.notifications, Mockito.never()).failedJobRun(any(), any(), any(), any());
    }

    @Test
    @DisplayName("the RunEventWatcher sequence passes: prestop (running status since 2026-11-26) THEN complete → usage and notification")
    void theWatcherSequenceStillWorks() {
        JobRun run = run("running");
        send(event("prestop", "running"));
        assertThat(run.getStatus()).isEqualTo("running");
        send(event("complete", "complete"));
        assertThat(this.stored).isEqualTo("complete");

        ArgumentCaptor<Boolean> finishing = ArgumentCaptor.forClass(Boolean.class);
        Mockito.verify(this.jobs, Mockito.times(2)).transitionRun(eq(this.tenant), eq(this.job), any(), finishing.capture());
        assertThat(finishing.getAllValues()).as("prestop does not finish the run, complete finishes it").containsExactly(false, true);
        assertThat(this.transitions).containsExactly(true, true);
        Mockito.verify(this.usages).createUsages(eq(this.tenant), anyList());
        Mockito.verify(this.notifications).completeJobRun(any(), any(), any(), any());
        Mockito.verify(this.destinations).onSuccess(any(), eq(this.tenant), eq(this.job), any(JobRun.class));
        Mockito.verify(this.triggers).onRunFinished(eq(this.tenant), eq("job"), eq("job-1"), eq("run-1"), eq("complete"), Mockito.anyInt());
    }

    @Test
    @DisplayName("2026-11-26: an event that does not FINISH the run (prestop from an older replica, POST …/events) sets no terminal status; complete sets status AND results in the same write")
    void onlyTheFinishingEventWritesATerminalStatus() {
        JobRun run = run("running");
        send(event("prestop", "complete"));
        assertThat(this.stored).as("the prestop of an older replica no longer finishes the run without its results").isEqualTo("running");
        assertThat(run.getMetadata() == null ? null : run.getMetadata().any().get("results")).isNull();
        Event end = event("complete", "complete");
        end.getMetadata().set("results", java.util.Map.of("rows", 3));
        send(end);
        assertThat(this.stored).isEqualTo("complete");
        assertThat(this.storedResults).as("written by the same transitionRun as the terminal status").containsExactly(null, java.util.Map.of("rows", 3));

        assertThat(EventManager.statusOf("prestop", "failed", "prestart")).isEqualTo("running");
        assertThat(EventManager.statusOf("prestop", "complete", "complete")).as("already finished: unchanged").isEqualTo("complete");
        assertThat(EventManager.statusOf("failed", "failed", "running")).isEqualTo("failed");
        assertThat(EventManager.statusOf("killed", "killed", "running")).isEqualTo("killed");
        assertThat(EventManager.statusOf("started", "running", "prestart")).isEqualTo("running");
        assertThat(EventManager.statusOf("succeeded", "succeeded", "running")).as("type outside the end types: no terminal status").isEqualTo("running");
    }

    @Test
    @DisplayName("security review: 'complete' replayed N times (new id, new at) → results, usage, onSuccess and triggers ONCE")
    void aReplayedEndHasNoSecondEffect() {
        run("running");
        for (int i = 0; i < 3; i++) {
            Event end = event("complete", "complete");
            end.setAt(NOW.plusSeconds(i));
            end.getMetadata().set("results", java.util.Map.of("rows", i));
            send(end);
        }
        assertThat(this.transitions).containsExactly(true, false, false);
        Mockito.verify(this.usages, Mockito.times(1)).createUsages(any(), anyList());
        Mockito.verify(this.notifications, Mockito.times(1)).completeJobRun(any(), any(), any(), any());
        Mockito.verify(this.destinations, Mockito.times(1)).onSuccess(any(), any(), any(Job.class), any(JobRun.class));
        Mockito.verify(this.triggers, Mockito.times(1)).onRunFinished(any(), any(), any(), any(), any(), Mockito.anyInt());
    }

    @Test
    @DisplayName("CONTINUOUS job (Deployment) that restarts: started/running at each startup, never blocked by the guard")
    void aContinuousRunRestartsFreely() {
        run("running").setContinuous(true);
        for (int i = 0; i < 3; i++) {
            Event restart = event("started", "running");
            restart.setAt(NOW.plusSeconds(60L * i));
            send(restart);
        }
        assertThat(this.transitions).containsExactly(true, true, true);
        assertThat(this.finished).isFalse();
        Mockito.verify(this.notifications, Mockito.times(3)).startedJobRun(any(), any(), any(), any());
    }

    @Test
    @DisplayName("two replicas: the one whose conditional UPDATE writes nothing triggers NO effect")
    void theLosingReplicaDoesNothing() {
        run("running");
        this.finished = true; // the other replica has just finished the run, with the same status
        this.stored = "complete";
        send(event("complete", "complete"));
        assertThat(this.transitions).containsExactly(false);
        Mockito.verify(this.usages, Mockito.never()).createUsages(any(), anyList());
        Mockito.verify(this.notifications, Mockito.never()).completeJobRun(any(), any(), any(), any());
        Mockito.verifyNoInteractions(this.destinations);
        Mockito.verify(this.triggers, Mockito.never()).onRunFinished(any(), any(), any(), any(), any(), Mockito.anyInt());
    }

    @Test
    @DisplayName("SQL and kill: started then complete (SQL runner) → effects once; a killed run (PATCH) that receives 'killed' from the device has no duplicate end effect")
    void otherPathsKeepTheirBehaviour() {
        run("pending");
        send(event("started", "running"));
        send(event("complete", "complete"));
        assertThat(this.transitions).containsExactly(true, true);
        Mockito.verify(this.notifications).startedJobRun(any(), any(), any(), any());
        Mockito.verify(this.notifications).completeJobRun(any(), any(), any(), any());

        // The killed PATCH writes the status without going through here (finished_at stays null); the device's "killed"
        // finishes the run once (no notification or usage for killed), the second does nothing.
        run("killed");
        this.finished = false;
        this.transitions.clear();
        send(event("killed", "killed"));
        send(event("killed", "killed"));
        assertThat(this.transitions).containsExactly(true, false);
    }

    @Test
    @DisplayName("a DEVICE run (without infrastructure): notification, but no instance or egress usage")
    void deviceRunsAreNotBilledAsPlatformInstances() {
        JobRun run = run("running");
        run.setInfrastructureId(null);
        run.setDeviceId("device-1");
        send(event("complete", "complete"));
        Mockito.verify(this.usages, Mockito.never()).createUsages(any(), anyList());
        Mockito.verify(this.notifications).completeJobRun(any(), any(), any(), any());
    }

    @Test
    @DisplayName("a finished workflow run is not rewritten either; a step event is not concerned")
    void workflowRunsAreGuardedToo() {
        Workflow workflow = new Workflow();
        workflow.setId("wf-1");
        WorkflowRun wrun = new WorkflowRun();
        wrun.setId("wrun-1");
        wrun.setStatus("failed");
        Mockito.when(this.workflows.findWorkflowById(this.tenant, "wf-1")).thenReturn(Mono.just(workflow));
        Mockito.when(this.workflows.findRunByWorkflowIdAndRunId(this.tenant, "wf-1", "wrun-1")).thenReturn(Mono.just(wrun));
        Event event = new Event();
        event.setTenantId("tenant-a");
        event.setObjectType("workflowrun");
        event.setObjectId("wrun-1");
        event.setType("complete");
        Metadata metadata = new Metadata();
        metadata.set("workflow_id", "wf-1");
        metadata.set("status", "complete");
        event.setMetadata(metadata);

        send(event);

        assertThat(wrun.getStatus()).isEqualTo("failed");
        Mockito.verify(this.workflows, Mockito.never()).updateRun(any(), any(), any());
    }
}

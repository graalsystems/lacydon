// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning;

import graal.systems.app.liquibase.GraalMigrations;
import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.LocalReplicaBus;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.RunningWorkflowRun;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.WorkflowRunStep;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.port.EventManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.storage.job.jdbc.R2dbcWorkflowRunStepRepositoryAdapterImpl;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.core.io.DefaultResourceLoader;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static graal.systems.system.domain.WorkflowDagTest.job;
import static graal.systems.system.domain.WorkflowDagTest.workflow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * The workflow engine against a REAL PostgreSQL migrated by Liquibase (changelog
 * {@code job-updates-1.18-workflow-steps}): the {@code workflow_run_step} table holds the two
 * guarantees everything depends on — an attempt is only reserved once (eight concurrent reservations,
 * one winner), a run only ends once — and, end to end, a run RESUMED by a second
 * engine after the first stops, then TWO engines (two replicas that believe themselves leader, two R2DBC
 * pools) on the same database that launch each step only once.
 */
class WorkflowEngineOnPostgresTest {

    private static final Instant T0 = Instant.parse("2026-10-10T08:00:00Z");
    private static ReplicaTestDatabase db;

    private final Tenant tenant = new Tenant();
    private JobManagerInputPort jobs;
    private WorkflowRepositoryAdapter workflows;
    private TenantRegistryAdapter tenants;
    private EventManagerInputPort events;
    private final Map<String, String> statuses = new ConcurrentHashMap<>();
    private final List<JobRun> lances = new CopyOnWriteArrayList<>();
    private final AtomicInteger sequence = new AtomicInteger();

    @BeforeAll
    static void migrate() throws Exception {
        db = ReplicaTestDatabase.create("workflow_engine");
        GraalMigrations migrations = new GraalMigrations(db.dataSource(), "graal", Map.of());
        migrations.setResourceLoader(new DefaultResourceLoader());
        migrations.afterPropertiesSet();
    }

    @BeforeEach
    void before() {
        this.tenant.setId("t-a");
        this.jobs = Mockito.mock(JobManagerInputPort.class);
        this.workflows = Mockito.mock(WorkflowRepositoryAdapter.class);
        this.tenants = Mockito.mock(TenantRegistryAdapter.class);
        this.events = Mockito.mock(EventManagerInputPort.class);
        Mockito.when(this.tenants.findTenantById("t-a")).thenReturn(Mono.just(this.tenant));
        Mockito.when(this.events.createEventForObjectTypeAndId(any(), any())).thenAnswer(inv -> Mono.just(inv.getArgument(1)));
        Mockito.when(this.jobs.createRunForJob(any(), anyString(), any())).thenAnswer(inv -> {
            JobRun created = inv.getArgument(2);
            created.setId(inv.<String>getArgument(1) + "-run-" + this.sequence.incrementAndGet());
            created.setJobId(inv.getArgument(1));
            this.lances.add(created);
            return Mono.just(created);
        });
        Mockito.when(this.jobs.findJobByJobId(any(), anyString())).thenAnswer(inv -> {
            Job job = new Job();
            job.setId(inv.getArgument(1));
            job.setProjectId("p-1");
            return Mono.just(job);
        });
        Mockito.when(this.jobs.findRunByJobIdAndRunId(any(), anyString(), anyString())).thenAnswer(inv -> {
            JobRun found = new JobRun();
            found.setId(inv.getArgument(2));
            found.setStatus(this.statuses.getOrDefault((String) inv.getArgument(2), "running"));
            return Mono.just(found);
        });
    }

    /** A workflow and its `running` run, in the database (the foreign keys), and returned by the mock repository. */
    private String given(Workflow wf) throws Exception {
        String wfId = "wf-" + UUID.randomUUID();
        String runId = "wr-" + UUID.randomUUID();
        db.execute("insert into s_system.workflow (id, tenant_id, project_id, identity_id, name, created, updated)"
                + " values ('" + wfId + "', 't-a', 'p-1', 'i-1', 'wf', now(), now())");
        db.execute("insert into s_system.workflow_run (id, tenant_id, workflow_id, project_id, infrastructure_id, status, name, created, updated)"
                + " values ('" + runId + "', 't-a', '" + wfId + "', 'p-1', 'infra-1', 'running', 'wf', '2026-10-10 08:00:00', now())");
        wf.setId(wfId);
        wf.setProjectId("p-1");
        WorkflowRun run = new WorkflowRun();
        run.setId(runId);
        run.setWorkflowId(wfId);
        run.setName("wf");
        run.setProjectId("p-1");
        run.setInfrastructureId("infra-1");
        run.setCreated(T0);
        Mockito.when(this.workflows.findWorkflowById(any(), Mockito.eq(wfId))).thenReturn(Mono.just(wf));
        Mockito.when(this.workflows.findRunByWorkflowIdAndRunId(any(), Mockito.eq(wfId), Mockito.eq(runId))).thenReturn(Mono.just(run));
        return runId;
    }

    /** A "replica": its own R2DBC pool on the common database. */
    private WorkflowEngine replica() {
        return new WorkflowEngine(new R2dbcWorkflowRunStepRepositoryAdapterImpl(db.newDatabaseClient()), this.workflows,
                this.tenants, this.jobs, this.events, LeaderElection.ALWAYS, new LocalReplicaBus(), () -> T0, true,
                Duration.ofSeconds(5), Duration.ofDays(3650), Duration.ofMinutes(2), 500, "http://localhost:8089");
    }

    private String status(String runId) {
        return new R2dbcWorkflowRunStepRepositoryAdapterImpl(db.newDatabaseClient()).runStatus("t-a", runId).block();
    }

    @Test
    @DisplayName("table: eight CONCURRENT reservations of the same attempt → only one wins; a run finishes only once")
    void uniqueReservationAndEnd() throws Exception {
        String runId = given(workflow(job("a")));
        R2dbcWorkflowRunStepRepositoryAdapterImpl store = new R2dbcWorkflowRunStepRepositoryAdapterImpl(db.newDatabaseClient());
        List<Boolean> wins = Flux.fromStream(IntStream.range(0, 8).boxed())
                .flatMap(i -> new R2dbcWorkflowRunStepRepositoryAdapterImpl(db.newDatabaseClient())
                        .reserve(new WorkflowRunStep(runId, "t-a", "a", 1, "job-a", null, WorkflowRunStep.STARTING, null, T0, T0))
                        .subscribeOn(Schedulers.parallel()))
                .collectList().block();
        assertThat(wins).containsOnlyOnce(true);
        assertThat(store.findSteps(runId).collectList().block()).hasSize(1);

        store.markRunning(runId, "a", 1, "jr-1", T0).block();
        store.markFinished(runId, "a", 1, WorkflowRunStep.SUCCEEDED, null, T0).block();
        store.markFinished(runId, "a", 1, WorkflowRunStep.FAILED, "too late", T0).block();
        WorkflowRunStep step = store.findSteps(runId).blockFirst();
        assertThat(step.status()).as("a finished attempt no longer changes").isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(step.jobRunId()).isEqualTo("jr-1");
        assertThat(step.created()).isEqualTo(T0);

        assertThat(store.findRunning(1000).map(RunningWorkflowRun::runId).collectList().block()).contains(runId);
        assertThat(store.finishRun("t-a", runId, "complete", T0).block()).isTrue();
        assertThat(store.finishRun("t-a", runId, "failed", T0).block()).as("already finished").isFalse();
        assertThat(store.finishRun("t-b", runId, "failed", T0).block()).as("another tenant").isFalse();
        assertThat(status(runId)).isEqualTo("complete");
        assertThat(store.findRunning(1000).map(RunningWorkflowRun::runId).collectList().block()).doesNotContain(runId);
    }

    @Test
    @DisplayName("RESTART: the replica that launched a dies; a new one, on the same database, launches b without rerunning a and finishes the run")
    void resumeAfterRestart() throws Exception {
        String runId = given(workflow(job("a"), job("b", "a")));
        WorkflowEngine beforeValue = replica();
        beforeValue.tick(T0).block();
        assertThat(this.lances).extracting(JobRun::getJobId).containsExactly("job-a");
        beforeValue.stop();

        this.lances.forEach(r -> this.statuses.put(r.getId(), "complete"));
        WorkflowEngine after = replica();
        after.tick(T0).block();
        assertThat(this.lances).extracting(JobRun::getJobId).containsExactly("job-a", "job-b");
        this.lances.forEach(r -> this.statuses.put(r.getId(), "complete"));
        after.tick(T0).block();
        assertThat(status(runId)).isEqualTo("complete");
    }

    @Test
    @DisplayName("TWO REPLICAS (two pools, both leader) tick at the same time on 5 runs: each step launched ONCE, each run finished once")
    void twoReplicas() throws Exception {
        List<String> runs = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) {
            runs.add(given(workflow(job("a"), job("b"), job("c", "a", "b"))));
        }
        WorkflowEngine un = replica();
        WorkflowEngine two = replica();
        for (int i = 0; i < 5; i++) {
            Flux.merge(un.tick(T0).subscribeOn(Schedulers.parallel()), two.tick(T0).subscribeOn(Schedulers.parallel()))
                    .blockLast(Duration.ofSeconds(30));
            this.lances.forEach(r -> this.statuses.put(r.getId(), "complete"));
        }
        assertThat(this.lances).hasSize(15);
        for (String runId : runs) {
            assertThat(status(runId)).isEqualTo("complete");
            assertThat(this.lances.stream().filter(r -> r.getDescription().endsWith(runId)).map(JobRun::getJobId))
                    .containsExactlyInAnyOrder("job-a", "job-b", "job-c");
        }
    }
}

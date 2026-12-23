// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning;

import graal.systems.app.liquibase.GraalMigrations;
import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.system.Backfill;
import graal.systems.system.BackfillItem;
import graal.systems.system.JobRun;
import graal.systems.system.LogicalDate;
import graal.systems.system.PlannedJob;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.WorkflowManagerInputPort;
import graal.systems.system.storage.job.jdbc.R2dbcBackfillRepositoryAdapterImpl;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * Backfills (registry F3.12) against a REAL PostgreSQL migrated by Liquibase (changelog
 * {@code job-updates-1.17-rattrapage-backfill}): a logical date of a target is held by only one
 * backfill at a time (partial unique index), the reservation respects parallelism even between two
 * replicas, and the launcher carries a backfill end to end — each run with its logical date, a quota
 * reached that puts the date back on hold, cancellation.
 */
class BackfillOnPostgresTest {

    private static final Instant NOW = Instant.parse("2026-10-10T12:00:00Z");
    private static ReplicaTestDatabase db;

    private final Tenant tenant = new Tenant();
    private JobManagerInputPort jobs;
    private TenantRegistryAdapter tenants;
    private final Map<String, String> statuses = new ConcurrentHashMap<>();
    private final List<JobRun> lances = new CopyOnWriteArrayList<>();
    private volatile boolean quotaReached;

    @BeforeAll
    static void migrate() throws Exception {
        db = ReplicaTestDatabase.create("backfills");
        GraalMigrations migrations = new GraalMigrations(db.dataSource(), "graal", Map.of());
        migrations.setResourceLoader(new DefaultResourceLoader());
        migrations.afterPropertiesSet();
    }

    @BeforeEach
    void before() throws Exception {
        db.execute("delete from s_system.backfill_item");
        db.execute("delete from s_system.backfill");
        this.tenant.setId("t-" + UUID.randomUUID());
        this.jobs = Mockito.mock(JobManagerInputPort.class);
        this.tenants = Mockito.mock(TenantRegistryAdapter.class);
        Mockito.when(this.tenants.findTenantById(this.tenant.getId())).thenReturn(Mono.just(this.tenant));
        Mockito.when(this.jobs.createRunForJob(any(), anyString(), any())).thenAnswer(inv -> {
            if (this.quotaReached) {
                return Mono.error(StandardErrorCodes.RESOURCE_QUOTA_EXCEEDED.wrapAsException("runs", "cpu", "1", "1", "1"));
            }
            JobRun run = inv.getArgument(2);
            run.setId("run-" + UUID.randomUUID());
            this.lances.add(run);
            return Mono.just(run);
        });
        Mockito.when(this.jobs.findRunByJobIdAndRunId(any(), anyString(), anyString())).thenAnswer(inv -> {
            JobRun run = new JobRun();
            run.setId(inv.getArgument(2));
            run.setStatus(this.statuses.getOrDefault((String) inv.getArgument(2), "running"));
            return Mono.just(run);
        });
    }

    private R2dbcBackfillRepositoryAdapterImpl store() {
        var factory = db.newConnectionFactory();
        return new R2dbcBackfillRepositoryAdapterImpl(org.springframework.r2dbc.core.DatabaseClient.create(factory),
                new R2dbcTransactionManager(factory));
    }

    private Backfill backfill(String jobId, int parallel) {
        Backfill b = new Backfill();
        b.setId(UUID.randomUUID().toString());
        b.setKind(PlannedJob.JOB);
        b.setTargetId(jobId);
        b.setStart(Instant.parse("2026-10-01T00:00:00Z"));
        b.setEnd(Instant.parse("2026-10-03T00:00:00Z"));
        b.setInfrastructureId("infra-1");
        b.setMaxParallel(parallel);
        b.setCreated(NOW);
        b.setUpdated(NOW);
        return b;
    }

    private static List<Instant> dayCount(int... days) {
        return java.util.Arrays.stream(days).mapToObj(d -> Instant.parse("2026-10-0" + d + "T00:00:00Z")).toList();
    }

    private BackfillRunner runner(R2dbcBackfillRepositoryAdapterImpl store) {
        return new BackfillRunner(store, this.tenants, this.jobs, Mockito.mock(WorkflowManagerInputPort.class),
                LeaderElection.ALWAYS, () -> NOW, false, Duration.ofSeconds(15), 20, "http://localhost:8089");
    }

    @Test
    @DisplayName("a logical date is held by only ONE backfill at a time: the second, which overlaps, is refused BACKFILL_OVERLAP and writes nothing")
    void overlapRefused() {
        R2dbcBackfillRepositoryAdapterImpl store = store();
        Backfill firstOne = store.create(this.tenant, backfill("job-1", 1), dayCount(1, 2, 3)).block();
        assertThat(firstOne.getTotal()).isEqualTo(3);
        assertThat(firstOne.getPending()).isEqualTo(3);
        assertThat(firstOne.getStatus()).isEqualTo(Backfill.RUNNING);

        Backfill second = backfill("job-1", 1);
        assertThatThrownBy(() -> store.create(this.tenant, second, dayCount(3)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("BACKFILL_OVERLAP");
        assertThat(store.find(this.tenant, PlannedJob.JOB, "job-1", second.getId()).block()).as("nothing written").isNull();
        assertThat(store.list(this.tenant, PlannedJob.JOB, "job-1", 10).collectList().block()).hasSize(1);

        // Cancelled, the first releases its PENDING dates: a new backfill can take them over.
        store.cancel(this.tenant, PlannedJob.JOB, "job-1", firstOne.getId(), NOW).collectList().block();
        assertThat(store.create(this.tenant, backfill("job-1", 1), dayCount(3)).block().getTotal()).isEqualTo(1);
    }

    @Test
    @DisplayName("two replicas reserve AT THE SAME TIME: never more than max_parallel dates launched, never the same one twice")
    void concurrentReservation() {
        R2dbcBackfillRepositoryAdapterImpl store = store();
        Backfill b = store.create(this.tenant, backfill("job-2", 2), dayCount(1, 2, 3)).block();
        List<BackfillItem> claimed = Flux.merge(
                        store().claimLaunchable(10, NOW).subscribeOn(Schedulers.parallel()),
                        store().claimLaunchable(10, NOW).subscribeOn(Schedulers.parallel()))
                .filter(i -> i.backfillId().equals(b.getId()))
                .collectList().block();
        assertThat(claimed).extracting(BackfillItem::logicalDate).doesNotHaveDuplicates();
        assertThat(claimed.size()).isBetween(1, 2);
        assertThat(store.find(this.tenant, PlannedJob.JOB, "job-2", b.getId()).block().getLaunched()).isLessThanOrEqualTo(2);
    }

    @Test
    @DisplayName("the launcher drives a backfill end to end: 2 at a time, logical date per run, then complete")
    void endToEnd() {
        R2dbcBackfillRepositoryAdapterImpl store = store();
        Backfill b = store.create(this.tenant, backfill("job-3", 2), dayCount(1, 2, 3)).block();
        BackfillRunner runner = runner(store);

        runner.tick(NOW).collectList().block();
        assertThat(this.lances).hasSize(2);
        assertThat(this.lances).extracting(r -> LogicalDate.of(r).orElseThrow())
                .containsExactly("2026-10-01T00:00:00Z", "2026-10-02T00:00:00Z");
        assertThat(this.lances.getFirst().getName()).isEqualTo("backfill-20261001-0000");

        runner.tick(NOW).collectList().block();
        assertThat(this.lances).as("parallelism 2: the third one waits").hasSize(2);

        this.statuses.put(this.lances.getFirst().getId(), "complete");
        this.statuses.put(this.lances.get(1).getId(), "failed");
        runner.tick(NOW).collectList().block();
        assertThat(this.lances).hasSize(3);
        this.statuses.put(this.lances.get(2).getId(), "complete");
        runner.tick(NOW).collectList().block();
        runner.tick(NOW).collectList().block();

        Backfill finished = store.find(this.tenant, PlannedJob.JOB, "job-3", b.getId()).block();
        assertThat(finished.getStatus()).isEqualTo(Backfill.COMPLETE);
        assertThat(finished.getSucceeded()).isEqualTo(2);
        assertThat(finished.getFailed()).isEqualTo(1);
    }

    @Test
    @DisplayName("a reached quota puts the date back to PENDING (nothing lost); it starts when the quota frees up")
    void quotaRequeues() {
        R2dbcBackfillRepositoryAdapterImpl store = store();
        Backfill b = store.create(this.tenant, backfill("job-4", 1), dayCount(1)).block();
        BackfillRunner runner = runner(store);
        this.quotaReached = true;
        runner.tick(NOW).collectList().block();
        assertThat(store.find(this.tenant, PlannedJob.JOB, "job-4", b.getId()).block().getPending()).isEqualTo(1);
        this.quotaReached = false;
        runner.tick(NOW).collectList().block();
        assertThat(this.lances).hasSize(1);
        assertThat(store.find(this.tenant, PlannedJob.JOB, "job-4", b.getId()).block().getLaunched()).isEqualTo(1);
    }

    @Test
    @DisplayName("cancel: pending dates go to cancelled, launched ones are returned (to kill their run)")
    void cancellation() {
        R2dbcBackfillRepositoryAdapterImpl store = store();
        Backfill b = store.create(this.tenant, backfill("job-5", 1), dayCount(1, 2)).block();
        runner(store).tick(NOW).collectList().block();
        List<BackfillItem> inProgress = store.cancel(this.tenant, PlannedJob.JOB, "job-5", b.getId(), NOW).collectList().block();
        assertThat(inProgress).hasSize(1);
        assertThat(inProgress.getFirst().runId()).isEqualTo(this.lances.getFirst().getId());
        Backfill cancelled = store.find(this.tenant, PlannedJob.JOB, "job-5", b.getId()).block();
        assertThat(cancelled.getStatus()).isEqualTo(Backfill.CANCELLED);
        assertThat(cancelled.getCancelled()).isEqualTo(1);
        Tenant another = new Tenant();
        another.setId("other");
        assertThat(store.cancel(another, PlannedJob.JOB, "job-5", b.getId(), NOW).collectList().block()).as("other tenant").isEmpty();
    }
}

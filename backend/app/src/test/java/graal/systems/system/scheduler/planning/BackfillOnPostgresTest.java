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
 * Les backfills (registre F3.12) contre un VRAI PostgreSQL migré par Liquibase (changelog
 * {@code job-updates-1.17-rattrapage-backfill}) : une date logique d'une cible n'est tenue que par un
 * backfill à la fois (index unique partiel), la réservation respecte le parallélisme même entre deux
 * répliques, et le lanceur mène un backfill de bout en bout — chaque run avec sa date logique, un quota
 * atteint qui remet la date en attente, l'annulation.
 */
class BackfillOnPostgresTest {

    private static final Instant NOW = Instant.parse("2026-10-10T12:00:00Z");
    private static ReplicaTestDatabase db;

    private final Tenant tenant = new Tenant();
    private JobManagerInputPort jobs;
    private TenantRegistryAdapter tenants;
    private final Map<String, String> statuts = new ConcurrentHashMap<>();
    private final List<JobRun> lances = new CopyOnWriteArrayList<>();
    private volatile boolean quotaAtteint;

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
            if (this.quotaAtteint) {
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
            run.setStatus(this.statuts.getOrDefault((String) inv.getArgument(2), "running"));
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

    private static List<Instant> jours(int... days) {
        return java.util.Arrays.stream(days).mapToObj(d -> Instant.parse("2026-10-0" + d + "T00:00:00Z")).toList();
    }

    private BackfillRunner runner(R2dbcBackfillRepositoryAdapterImpl store) {
        return new BackfillRunner(store, this.tenants, this.jobs, Mockito.mock(WorkflowManagerInputPort.class),
                LeaderElection.ALWAYS, () -> NOW, false, Duration.ofSeconds(15), 20, "http://localhost:8089");
    }

    @Test
    @DisplayName("une date logique n'est tenue que par UN backfill à la fois : le second, qui recouvre, est refusé BACKFILL_OVERLAP et n'écrit rien")
    void recouvrementRefuse() {
        R2dbcBackfillRepositoryAdapterImpl store = store();
        Backfill premier = store.create(this.tenant, backfill("job-1", 1), jours(1, 2, 3)).block();
        assertThat(premier.getTotal()).isEqualTo(3);
        assertThat(premier.getPending()).isEqualTo(3);
        assertThat(premier.getStatus()).isEqualTo(Backfill.RUNNING);

        Backfill second = backfill("job-1", 1);
        assertThatThrownBy(() -> store.create(this.tenant, second, jours(3)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("BACKFILL_OVERLAP");
        assertThat(store.find(this.tenant, PlannedJob.JOB, "job-1", second.getId()).block()).as("rien d'écrit").isNull();
        assertThat(store.list(this.tenant, PlannedJob.JOB, "job-1", 10).collectList().block()).hasSize(1);

        // Annulé, le premier libère ses dates EN ATTENTE : un nouveau backfill peut les reprendre.
        store.cancel(this.tenant, PlannedJob.JOB, "job-1", premier.getId(), NOW).collectList().block();
        assertThat(store.create(this.tenant, backfill("job-1", 1), jours(3)).block().getTotal()).isEqualTo(1);
    }

    @Test
    @DisplayName("deux répliques réservent EN MÊME TEMPS : jamais plus que max_parallel dates lancées, jamais deux fois la même")
    void reservationConcurrente() {
        R2dbcBackfillRepositoryAdapterImpl store = store();
        Backfill b = store.create(this.tenant, backfill("job-2", 2), jours(1, 2, 3)).block();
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
    @DisplayName("le lanceur mène un backfill de bout en bout : 2 à la fois, date logique par run, puis complete")
    void deBoutEnBout() {
        R2dbcBackfillRepositoryAdapterImpl store = store();
        Backfill b = store.create(this.tenant, backfill("job-3", 2), jours(1, 2, 3)).block();
        BackfillRunner runner = runner(store);

        runner.tick(NOW).collectList().block();
        assertThat(this.lances).hasSize(2);
        assertThat(this.lances).extracting(r -> LogicalDate.of(r).orElseThrow())
                .containsExactly("2026-10-01T00:00:00Z", "2026-10-02T00:00:00Z");
        assertThat(this.lances.getFirst().getName()).isEqualTo("backfill-20261001-0000");

        runner.tick(NOW).collectList().block();
        assertThat(this.lances).as("parallélisme 2 : la troisième attend").hasSize(2);

        this.statuts.put(this.lances.getFirst().getId(), "complete");
        this.statuts.put(this.lances.get(1).getId(), "failed");
        runner.tick(NOW).collectList().block();
        assertThat(this.lances).hasSize(3);
        this.statuts.put(this.lances.get(2).getId(), "complete");
        runner.tick(NOW).collectList().block();
        runner.tick(NOW).collectList().block();

        Backfill fini = store.find(this.tenant, PlannedJob.JOB, "job-3", b.getId()).block();
        assertThat(fini.getStatus()).isEqualTo(Backfill.COMPLETE);
        assertThat(fini.getSucceeded()).isEqualTo(2);
        assertThat(fini.getFailed()).isEqualTo(1);
    }

    @Test
    @DisplayName("un quota atteint remet la date EN ATTENTE (rien perdu) ; elle part quand le quota se libère")
    void quotaRemetEnAttente() {
        R2dbcBackfillRepositoryAdapterImpl store = store();
        Backfill b = store.create(this.tenant, backfill("job-4", 1), jours(1)).block();
        BackfillRunner runner = runner(store);
        this.quotaAtteint = true;
        runner.tick(NOW).collectList().block();
        assertThat(store.find(this.tenant, PlannedJob.JOB, "job-4", b.getId()).block().getPending()).isEqualTo(1);
        this.quotaAtteint = false;
        runner.tick(NOW).collectList().block();
        assertThat(this.lances).hasSize(1);
        assertThat(store.find(this.tenant, PlannedJob.JOB, "job-4", b.getId()).block().getLaunched()).isEqualTo(1);
    }

    @Test
    @DisplayName("annuler : les dates en attente passent cancelled, celles lancées sont rendues (pour tuer leur run)")
    void annulation() {
        R2dbcBackfillRepositoryAdapterImpl store = store();
        Backfill b = store.create(this.tenant, backfill("job-5", 1), jours(1, 2)).block();
        runner(store).tick(NOW).collectList().block();
        List<BackfillItem> enCours = store.cancel(this.tenant, PlannedJob.JOB, "job-5", b.getId(), NOW).collectList().block();
        assertThat(enCours).hasSize(1);
        assertThat(enCours.getFirst().runId()).isEqualTo(this.lances.getFirst().getId());
        Backfill annule = store.find(this.tenant, PlannedJob.JOB, "job-5", b.getId()).block();
        assertThat(annule.getStatus()).isEqualTo(Backfill.CANCELLED);
        assertThat(annule.getCancelled()).isEqualTo(1);
        Tenant autre = new Tenant();
        autre.setId("autre");
        assertThat(store.cancel(autre, PlannedJob.JOB, "job-5", b.getId(), NOW).collectList().block()).as("autre locataire").isEmpty();
    }
}

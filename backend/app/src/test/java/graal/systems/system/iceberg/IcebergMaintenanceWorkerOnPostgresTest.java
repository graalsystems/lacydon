package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.ConflictException;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import graal.systems.core.NothingWrittenException;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableMaintenance;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.system.adapter.IcebergMaintenanceEngineAdapter;
import graal.systems.system.port.TenantManagerInputPort;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static graal.systems.core.catalog.TableMaintenance.Operation.EXPIRE_SNAPSHOTS;
import static graal.systems.core.catalog.TableMaintenance.Operation.OPTIMIZE;
import static graal.systems.core.catalog.TableMaintenance.Operation.REMOVE_ORPHAN_FILES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The maintenance queue on a REAL PostgreSQL (changelog {@code job-updates-2026-12-24-iceberg-table-maintenance})
 * and its worker (ADR 0135), with a scripted engine: one active request per table, one at a time per tenant, a lost
 * worker taken over, a commit race run again, a stopped engine waited for.
 */
class IcebergMaintenanceWorkerOnPostgresTest {

    static ReplicaTestDatabase db;
    static DatabaseClient client;

    @BeforeAll
    static void base() throws Exception {
        db = ReplicaTestDatabase.create("iceberg_maintenance");
        db.migrate("s_system", "classpath:/db/changelog/db.changelog-job-master.xml");
        client = db.newDatabaseClient();
    }

    @BeforeEach
    void empty() throws Exception {
        db.execute("delete from s_system.iceberg_table_maintenance");
    }

    /** A Trino that records what it is asked and fails as it is told to. */
    private static final class ScriptedEngine implements IcebergMaintenanceEngineAdapter {
        final List<String> calls = new CopyOnWriteArrayList<>();
        final ConcurrentLinkedQueue<RuntimeException> failures = new ConcurrentLinkedQueue<>();
        final AtomicInteger measures = new AtomicInteger();
        volatile boolean running = true;
        volatile boolean supported = true;

        @Override
        public boolean supported() {
            return this.supported;
        }

        @Override
        public Mono<String> runningEngine(Tenant tenant) {
            return this.running ? Mono.just("dwh-1") : Mono.empty();
        }

        @Override
        public Mono<TableMaintenance.Measure> measure(Tenant tenant, String engineId, String table, Duration timeout) {
            return Mono.fromSupplier(() -> this.measures.getAndIncrement() == 0
                    ? TableMaintenance.Measure.of(200, 2000, 201) : TableMaintenance.Measure.of(1, 900, 1));
        }

        @Override
        public Mono<Void> execute(Tenant tenant, String engineId, String table, TableMaintenance.Operation operation, int retentionDays,
                                  Integer mergeBelowMb, Duration timeout) {
            return Mono.fromRunnable(() -> {
                this.calls.add(operation.value() + " " + table + " " + retentionDays + " " + mergeBelowMb);
                RuntimeException e = this.failures.poll();
                if (e != null) {
                    throw e;
                }
            });
        }
    }

    private final ScriptedEngine engine = new ScriptedEngine();
    private final IcebergMaintenanceSettings settings = new IcebergMaintenanceSettings(true, Duration.ofSeconds(1), 4,
            Duration.ofMinutes(1), Duration.ofMinutes(10), Duration.ofHours(24), Duration.ofMillis(1), Duration.ofMillis(5), 3,
            Duration.ofDays(180));

    private R2dbcIcebergMaintenanceStore store() {
        return new R2dbcIcebergMaintenanceStore(client);
    }

    private IcebergMaintenances port() {
        return new IcebergMaintenances(store(), this.engine, this.settings);
    }

    private IcebergMaintenanceWorker worker() {
        TenantManagerInputPort tenants = Mockito.mock(TenantManagerInputPort.class);
        Mockito.when(tenants.findTenantById(Mockito.anyString())).thenAnswer(i -> Mono.just(tenant(i.getArgument(0))));
        return new IcebergMaintenanceWorker(store(), this.engine, tenants, LeaderElection.ALWAYS, this.settings);
    }

    private static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        return tenant;
    }

    private TableMaintenance ask(String tenantId, String table, String... operations) {
        return port().enqueue(tenant(tenantId), table, new TableMaintenance.Request(List.of(operations), null, null), "ada").block();
    }

    private TableMaintenance read(String tenantId, String table, String id) {
        return store().find(tenantId, table, id).block();
    }

    private static Map<String, Object> row(String id) {
        return client.sql("select * from s_system.iceberg_table_maintenance where id = :id").bind("id", id).fetch().one().block();
    }

    @Test
    @DisplayName("queued, run in the fixed order, measured before and after: succeeded")
    void queuedThenSucceeded() {
        TableMaintenance asked = port().enqueue(tenant("acme"), "ventes",
                new TableMaintenance.Request(List.of("remove_orphan_files", "optimize", "expire_snapshots", "optimize"), 30, 64), "ada").block();
        assertThat(asked.state()).isEqualTo(TableMaintenance.State.QUEUED);
        assertThat(asked.operations()).containsExactly(OPTIMIZE, EXPIRE_SNAPSHOTS, REMOVE_ORPHAN_FILES);

        assertThat(worker().once().block()).isNotNull();

        TableMaintenance done = read("acme", "ventes", asked.id());
        assertThat(done.state()).isEqualTo(TableMaintenance.State.SUCCEEDED);
        assertThat(done.requestedBy()).isEqualTo("ada");
        assertThat(done.before()).isEqualTo(new TableMaintenance.Measure(200, 10, 2000, 201));
        assertThat(done.after()).isEqualTo(new TableMaintenance.Measure(1, 900, 900, 1));
        assertThat(done.durationMs()).isNotNegative();
        assertThat(this.engine.calls).containsExactly("optimize ventes 30 64", "expire_snapshots ventes 30 64",
                "remove_orphan_files ventes 30 64");
        assertThat(worker().once().block()).isNull();
    }

    @Test
    @DisplayName("one active maintenance per table: the second request is a conflict, until the first is over")
    void oneActivePerTable() {
        ask("acme", "ventes", "optimize");
        assertThatThrownBy(() -> ask("acme", "ventes", "optimize")).isInstanceOf(ConflictException.class);
        ask("acme", "achats", "optimize");
        ask("globex", "ventes", "optimize");
        worker().once().block();
        worker().once().block();
        worker().once().block();
        assertThat(ask("acme", "ventes", "optimize").state()).isEqualTo(TableMaintenance.State.QUEUED);
        assertThat(port().latest(tenant("acme"), "ventes", 10).collectList().block()).extracting(TableMaintenance::state)
                .containsExactly(TableMaintenance.State.QUEUED, TableMaintenance.State.SUCCEEDED);
    }

    @Test
    @DisplayName("one at a time per tenant: its second table waits for the first, another tenant's passes")
    void oneAtATimePerTenant() {
        ask("acme", "ventes", "optimize");
        ask("acme", "achats", "optimize");
        ask("globex", "stock", "optimize");
        Instant now = Instant.now();
        assertThat(store().claim(now, Duration.ofMinutes(10)).block().table()).isEqualTo("ventes");
        assertThat(store().claim(now, Duration.ofMinutes(10)).block().tenantId()).isEqualTo("globex");
        assertThat(store().claim(now, Duration.ofMinutes(10)).block()).isNull();
    }

    @Test
    @DisplayName("a lost worker: its request is taken over once the lease is over, without redoing what was done")
    void takeover() {
        String id = ask("acme", "ventes", "optimize", "expire_snapshots").id();
        R2dbcIcebergMaintenanceStore store = store();
        IcebergMaintenanceStore.Job lost = store.claim(Instant.now(), Duration.ofMillis(1)).block();
        store.start(lost, Instant.now()).block();
        store.before(lost, TableMaintenance.Measure.of(5, 50, 6)).block();
        store.done(lost, java.util.Set.of(OPTIMIZE)).block();
        sleep(20);

        worker().once().block();

        assertThat(this.engine.calls).containsExactly("expire_snapshots ventes 7 null");
        assertThat(read("acme", "ventes", id).state()).isEqualTo(TableMaintenance.State.SUCCEEDED);
        assertThat(read("acme", "ventes", id).before()).isEqualTo(TableMaintenance.Measure.of(5, 50, 6));
        assertThat(row(id).get("takeovers")).isEqualTo(1);
        // the worker that lost it writes nothing any more
        store.fail(lost, Instant.now(), "late").block();
        assertThat(store.renew(lost, Instant.now(), Duration.ofMinutes(10)).block()).isFalse();
        assertThat(read("acme", "ventes", id).state()).isEqualTo(TableMaintenance.State.SUCCEEDED);
    }

    @Test
    @DisplayName("a request whose workers keep disappearing is abandoned")
    void tooManyTakeovers() throws Exception {
        String id = ask("acme", "ventes", "optimize").id();
        db.execute("update s_system.iceberg_table_maintenance set state = 'running', takeovers = 3");

        worker().once().block();

        assertThat(read("acme", "ventes", id).state()).isEqualTo(TableMaintenance.State.FAILED);
        assertThat(this.engine.calls).isEmpty();
    }

    @Test
    @DisplayName("a commit race is run twice more; a third loss fails the request with that reason")
    void commitConflicts() {
        String id = ask("acme", "ventes", "optimize").id();
        this.engine.failures.add(new IcebergMaintenanceEngineAdapter.CommitConflict("Failed to commit"));
        this.engine.failures.add(new IcebergMaintenanceEngineAdapter.CommitConflict("Failed to commit"));
        worker().once().block();
        assertThat(read("acme", "ventes", id).state()).isEqualTo(TableMaintenance.State.SUCCEEDED);
        assertThat(this.engine.calls).hasSize(3);

        String second = ask("acme", "ventes", "optimize").id();
        for (int i = 0; i < 3; i++) {
            this.engine.failures.add(new IcebergMaintenanceEngineAdapter.CommitConflict("Failed to commit"));
        }
        worker().once().block();
        TableMaintenance failed = read("acme", "ventes", second);
        assertThat(failed.state()).isEqualTo(TableMaintenance.State.FAILED);
        assertThat(failed.error()).contains("another write committed at the same time, 3 times");
        assertThat(this.engine.calls).hasSize(6);
    }

    @Test
    @DisplayName("any other failure fails the request at once, with the engine's words")
    void engineError() {
        String id = ask("acme", "ventes", "optimize", "remove_orphan_files").id();
        this.engine.failures.add(new IllegalStateException("Table not found"));
        worker().once().block();
        assertThat(read("acme", "ventes", id).error()).isEqualTo("Table not found");
        assertThat(this.engine.calls).hasSize(1);
    }

    @Test
    @DisplayName("no running engine: the request waits; after 24 h it fails and says what to do")
    void stoppedEngine() throws Exception {
        this.engine.running = false;
        String id = ask("acme", "ventes", "optimize").id();

        worker().once().block();

        TableMaintenance waiting = read("acme", "ventes", id);
        assertThat(waiting.state()).isEqualTo(TableMaintenance.State.QUEUED);
        assertThat(waiting.waitingForEngine()).isTrue();
        assertThat(waiting.startedAt()).isNull();

        db.execute("update s_system.iceberg_table_maintenance set requested_at = requested_at - interval '25 hours'");
        sleep(20);
        worker().once().block();

        TableMaintenance failed = read("acme", "ventes", id);
        assertThat(failed.state()).isEqualTo(TableMaintenance.State.FAILED);
        assertThat(failed.error()).contains("24 h").contains("start it");
        assertThat(this.engine.calls).isEmpty();
    }

    @Test
    @DisplayName("an engine that stops answering in the middle: back to the queue, resumed when it returns")
    void engineLost() {
        String id = ask("acme", "ventes", "optimize").id();
        this.engine.failures.add(new IcebergMaintenanceEngineAdapter.EngineUnavailable("connection refused"));
        worker().once().block();
        assertThat(read("acme", "ventes", id).state()).isEqualTo(TableMaintenance.State.QUEUED);
        sleep(20);
        worker().once().block();
        assertThat(read("acme", "ventes", id).state()).isEqualTo(TableMaintenance.State.SUCCEEDED);
    }

    @Test
    @DisplayName("a queued request can be cancelled; a running or finished one cannot")
    void cancel() {
        String id = ask("acme", "ventes", "optimize").id();
        assertThat(port().cancel(tenant("acme"), "ventes", id).block().state()).isEqualTo(TableMaintenance.State.CANCELLED);
        assertThat(worker().once().block()).isNull();
        assertThatThrownBy(() -> port().cancel(tenant("acme"), "ventes", id).block()).isInstanceOf(ConflictException.class);
        assertThatThrownBy(() -> port().cancel(tenant("globex"), "ventes", id).block()).isInstanceOf(NothingWrittenException.class);

        String running = ask("acme", "ventes", "optimize").id();
        store().claim(Instant.now(), Duration.ofMinutes(10)).block();
        assertThatThrownBy(() -> port().cancel(tenant("acme"), "ventes", running).block()).isInstanceOf(ConflictException.class);
    }

    @Test
    @DisplayName("never less than 7 days, known operations only")
    void validation() {
        for (TableMaintenance.Request request : List.of(
                new TableMaintenance.Request(List.of(), null, null),
                new TableMaintenance.Request(List.of("vacuum"), null, null),
                new TableMaintenance.Request(List.of("expire_snapshots"), 6, null),
                new TableMaintenance.Request(List.of("remove_orphan_files"), 0, null),
                new TableMaintenance.Request(List.of("optimize"), null, 0),
                new TableMaintenance.Request(List.of("optimize"), null, 4096))) {
            assertThatThrownBy(() -> port().enqueue(tenant("acme"), "ventes", request, "ada").block())
                    .as(String.valueOf(request)).isInstanceOf(InternalException.class);
        }
        assertThat(port().latest(tenant("acme"), "ventes", 10).collectList().block()).isEmpty();
    }

    @Test
    @DisplayName("switched off, or no lake for a dedicated engine: 501 feature_disabled")
    void switchedOff() {
        this.engine.supported = false;
        assertThatThrownBy(() -> ask("acme", "ventes", "optimize")).isInstanceOf(FeatureDisabledException.class);
        assertThatThrownBy(() -> port().latest(tenant("acme"), "ventes", 10).blockLast()).isInstanceOf(FeatureDisabledException.class);
    }

    @Test
    @DisplayName("Old finished requests are erased; a recent one and an old queued one stay")
    void historyRetention() {
        TableMaintenance old = ask("t1", "a", "optimize");
        worker().once().block();
        TableMaintenance recent = ask("t1", "b", "optimize");
        worker().once().block();
        TableMaintenance waiting = ask("t1", "c", "optimize");
        client.sql("update s_system.iceberg_table_maintenance set finished_at = now() - interval '181 days' where id = :id")
                .bind("id", old.id()).fetch().rowsUpdated().block();
        client.sql("update s_system.iceberg_table_maintenance set requested_at = now() - interval '400 days' where id = :id")
                .bind("id", waiting.id()).fetch().rowsUpdated().block();

        // a new worker purges at its first step
        worker().once().block();

        assertThat(read("t1", "a", old.id())).isNull();
        assertThat(read("t1", "b", recent.id())).isNotNull();
        assertThat(read("t1", "c", waiting.id())).isNotNull();
    }

    @Test
    @DisplayName("A deleted tenant leaves nothing behind, the others keep theirs")
    void forgetTenant() {
        TableMaintenance gone = ask("t1", "a", "optimize");
        TableMaintenance kept = ask("t2", "a", "optimize");

        port().forgetTenant("t1").block();

        assertThat(read("t1", "a", gone.id())).isNull();
        assertThat(read("t2", "a", kept.id())).isNotNull();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}

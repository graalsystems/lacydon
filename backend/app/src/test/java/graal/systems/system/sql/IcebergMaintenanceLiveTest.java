package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableMaintenance;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.system.DataWarehouse;
import graal.systems.system.TrinoOptions;
import graal.systems.system.adapter.EngineWriterCredentialsAdapter;
import graal.systems.system.adapter.IcebergCatalogAccessAdapter;
import graal.systems.system.iceberg.IcebergMaintenanceSettings;
import graal.systems.system.iceberg.IcebergMaintenanceWorker;
import graal.systems.system.iceberg.IcebergMaintenances;
import graal.systems.system.iceberg.R2dbcIcebergMaintenanceStore;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Mono;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.net.URI;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Table maintenance (ADR 0135) on a REAL Trino, an Iceberg REST catalog and an object store: the queue, the worker
 * and the statements of the platform; only the path to the engine is replaced (plain HTTP to a local Trino). Runs
 * only when asked: {@code GRAAL_LIVE_TRINO=jdbc:trino://127.0.0.1:<port>}, {@code GRAAL_LIVE_S3} (bucket
 * {@code lake}), {@code GRAAL_LIVE_S3_KEY} and {@code GRAAL_LIVE_S3_SECRET}. The engine carries the platform's
 * {@code rules.json} for tenant {@code a}, plus an {@code admin} user allowed everything, to show what a retention
 * below the floor deletes.
 */
@EnabledIfEnvironmentVariable(named = "GRAAL_LIVE_TRINO", matches = ".+")
class IcebergMaintenanceLiveTest {

    private final String url = System.getenv("GRAAL_LIVE_TRINO");
    private final Tenant tenant = tenant();
    /** Tables are new at each run: the catalog refuses to purge a dropped one (ADR 0117). */
    private final String run = Long.toString(System.currentTimeMillis() % 1_000_000, 36);

    private static Tenant tenant() {
        Tenant t = new Tenant();
        t.setId("a");
        return t;
    }

    private Connection as(String user) throws SQLException {
        return DriverManager.getConnection(this.url, user, null);
    }

    private void sql(String user, String... statements) throws SQLException {
        try (Connection c = as(user); Statement s = c.createStatement()) {
            for (String statement : statements) {
                s.execute(statement);
                try (ResultSet rs = s.getResultSet()) {
                    while (rs != null && rs.next()) {
                        // drained: waits for the commit
                    }
                }
            }
        }
    }

    private long one(String user, String query) throws SQLException {
        try (Connection c = as(user); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(query)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private void table(String name, int inserts) throws SQLException {
        sql("graal_writer", "CREATE TABLE iceberg.t_a." + name + " (id bigint, label varchar)");
        try (Connection c = as("graal_writer"); Statement s = c.createStatement()) {
            for (int i = 0; i < inserts; i++) {
                s.execute("INSERT INTO iceberg.t_a." + name + " VALUES (" + i + ", 'row-" + i + "')");
            }
        }
    }

    private static S3Client s3() {
        return S3Client.builder().endpointOverride(URI.create(System.getenv("GRAAL_LIVE_S3")))
                .region(Region.US_EAST_1).forcePathStyle(true)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        System.getenv("GRAAL_LIVE_S3_KEY"), System.getenv("GRAAL_LIVE_S3_SECRET"))))
                .build();
    }

    private static List<String> keys(String table) {
        try (S3Client s3 = s3()) {
            return s3.listObjectsV2Paginator(r -> r.bucket("lake")).contents().stream().map(S3Object::key)
                    .filter(key -> key.contains("/" + table + "-") || key.contains("/" + table + "/"))
                    .toList();
        }
    }

    /** Objects of the table's directory per kind of file. */
    private static Map<String, Integer> bucket(String table) {
        Map<String, Integer> kinds = new TreeMap<>();
        keys(table).forEach(key -> kinds.merge(key.substring(key.lastIndexOf('.') + 1), 1, Integer::sum));
        return kinds;
    }

    private static void plantOrphan(String table) {
        String data = keys(table).stream().filter(key -> key.endsWith(".parquet")).findFirst().orElseThrow();
        try (S3Client s3 = s3()) {
            s3.putObject(r -> r.bucket("lake").key(data.substring(0, data.lastIndexOf('/')) + "/orphan.parquet"),
                    RequestBody.fromString("left behind by a failed write"));
        }
    }

    private static boolean orphanExists(String table) {
        return keys(table).stream().anyMatch(key -> key.endsWith("/orphan.parquet"));
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T bean) {
        ObjectProvider<T> provider = Mockito.mock(ObjectProvider.class);
        Mockito.when(provider.getIfAvailable()).thenReturn(bean);
        Mockito.when(provider.getObject()).thenReturn(bean);
        return provider;
    }

    private TrinoTableMaintenance engine() throws SQLException {
        DataWarehouse warehouse = new DataWarehouse();
        warehouse.setId("dwh-live");
        warehouse.setType("managed");
        warehouse.setInfrastructureId("infra");
        TrinoOptions options = new TrinoOptions();
        options.setHost("localhost");
        warehouse.setOptions(options);

        JdbcDataWarehouseSqlAdapter jdbc = Mockito.mock(JdbcDataWarehouseSqlAdapter.class);
        Mockito.when(jdbc.dedicatedConnection(Mockito.any(), Mockito.eq("graal_writer"), Mockito.any(), Mockito.anyInt()))
                .thenAnswer(i -> as("graal_writer"));
        EngineWriterCredentialsAdapter writer = Mockito.mock(EngineWriterCredentialsAdapter.class);
        Mockito.when(writer.writerUser()).thenReturn("graal_writer");
        Mockito.when(writer.catalog()).thenReturn("iceberg");
        Mockito.when(writer.writerPasswords(Mockito.any(), Mockito.anyString())).thenReturn(Mono.just(List.of("unused")));
        DataWarehouseManagerInputPort warehouses = Mockito.mock(DataWarehouseManagerInputPort.class);
        Mockito.when(warehouses.findTenantTrino(Mockito.any())).thenReturn(Mono.just(warehouse));
        Mockito.when(warehouses.findDataWarehouseById(Mockito.any(), Mockito.anyString())).thenReturn(Mono.just(warehouse));
        IcebergCatalogAccessAdapter lake = Mockito.mock(IcebergCatalogAccessAdapter.class);
        Mockito.when(lake.enabled()).thenReturn(true);
        Mockito.when(lake.rest()).thenReturn(true);
        return new TrinoTableMaintenance(provider(jdbc), provider(writer), provider(warehouses), provider(lake),
                "http://issuer.test");
    }

    private TableMaintenance await(IcebergMaintenances port, String table, String id) throws InterruptedException {
        for (int i = 0; i < 900; i++) {
            TableMaintenance m = port.find(this.tenant, table, id).block();
            if (m.state() != TableMaintenance.State.QUEUED && m.state() != TableMaintenance.State.RUNNING) {
                return m;
            }
            Thread.sleep(1000);
        }
        throw new AssertionError("maintenance not finished after 15 minutes");
    }

    private static void report(String what, Object value) {
        System.out.println("LIVE " + what + ": " + value);
    }

    @Test
    @DisplayName("200 small inserts, the three operations, writes during optimize, the floor and the reader")
    void onARealEngine() throws Exception {
        String ev = "ev_" + this.run;
        String busyTable = "busy_" + this.run;
        String race = "race_" + this.run;
        String readonly = "readonly_" + this.run;
        ReplicaTestDatabase db = ReplicaTestDatabase.create("iceberg_maintenance_live");
        db.migrate("s_system", "classpath:/db/changelog/db.changelog-job-master.xml");
        R2dbcIcebergMaintenanceStore store = new R2dbcIcebergMaintenanceStore(db.newDatabaseClient());
        TrinoTableMaintenance engine = engine();
        IcebergMaintenanceSettings settings = new IcebergMaintenanceSettings(true, Duration.ofSeconds(1), 2,
                Duration.ofMinutes(20), Duration.ofMinutes(10), Duration.ofHours(1), Duration.ofSeconds(5),
                Duration.ofSeconds(5), 3, Duration.ofDays(180));
        IcebergMaintenances port = new IcebergMaintenances(store, engine, settings);
        TenantManagerInputPort tenants = Mockito.mock(TenantManagerInputPort.class);
        Mockito.when(tenants.findTenantById("a")).thenReturn(Mono.just(this.tenant));
        IcebergMaintenanceWorker worker = new IcebergMaintenanceWorker(store, engine, tenants, LeaderElection.ALWAYS, settings);
        worker.start();
        try {
            // --- the three operations on a table of 200 small inserts ---------------------------------
            table(ev, 200);
            report("bucket before", bucket(ev));
            // a file no snapshot refers to, as a failed write leaves behind
            plantOrphan(ev);
            report("bucket with one orphan", bucket(ev));
            TableMaintenance asked = port.enqueue(this.tenant, ev, new TableMaintenance.Request(
                    List.of("optimize", "expire_snapshots", "remove_orphan_files"), 7, null), "live").block();
            TableMaintenance done = await(port, ev, asked.id());
            report("three operations", done);
            report("bucket after (7 days)", bucket(ev));
            assertThat(orphanExists(ev)).as("an orphan younger than the retention is kept").isTrue();
            assertThat(done.state()).isEqualTo(TableMaintenance.State.SUCCEEDED);
            assertThat(done.before().dataFiles()).isEqualTo(200);
            assertThat(done.after().dataFiles()).isLessThan(5);
            assertThat(one("graal_writer", "SELECT count(*) FROM iceberg.t_a." + ev)).isEqualTo(200);

            // --- what nobody but the platform's own floor protects ------------------------------------
            assertThatThrownBy(() -> sql("graal_writer", "SET SESSION iceberg.expire_snapshots_min_retention = '0s'"))
                    .hasMessageContaining("Access Denied");
            assertThatThrownBy(() -> sql("graal_writer", "SET SESSION iceberg.remove_orphan_files_min_retention = '0s'"))
                    .hasMessageContaining("Access Denied");
            assertThatThrownBy(() -> sql("graal_writer",
                    "ALTER TABLE iceberg.t_a." + ev + " EXECUTE expire_snapshots(retention_threshold => '1d')"))
                    .hasMessageContaining("shorter than the minimum retention");
            // what the two destructive operations delete once something is old enough (the floor lifted by admin)
            try (Connection c = as("admin"); Statement s = c.createStatement()) {
                s.execute("SET SESSION iceberg.expire_snapshots_min_retention = '0s'");
                s.execute("SET SESSION iceberg.remove_orphan_files_min_retention = '0s'");
                s.execute("ALTER TABLE iceberg.t_a." + ev + " EXECUTE expire_snapshots(retention_threshold => '0s')");
                report("snapshots after expire (0s)", one("graal_writer", "SELECT count(*) FROM iceberg.t_a.\"" + ev + "$snapshots\""));
                report("bucket after expire (0s)", bucket(ev));
                s.execute("ALTER TABLE iceberg.t_a." + ev + " EXECUTE remove_orphan_files(retention_threshold => '0s')");
                report("bucket after orphans (0s)", bucket(ev));
                assertThat(orphanExists(ev)).isFalse();
            }
            assertThat(one("graal_writer", "SELECT count(*) FROM iceberg.t_a." + ev)).isEqualTo(200);

            // --- a table written during optimize -----------------------------------------------------
            table(busyTable, 100);
            AtomicBoolean stop = new AtomicBoolean();
            AtomicInteger written = new AtomicInteger();
            CompletableFuture<Void> writer = CompletableFuture.runAsync(() -> {
                try (Connection c = as("graal_writer"); Statement s = c.createStatement()) {
                    while (!stop.get()) {
                        s.execute("INSERT INTO iceberg.t_a." + busyTable + " VALUES (1000, 'during')");
                        written.incrementAndGet();
                    }
                } catch (SQLException e) {
                    throw new IllegalStateException(e);
                }
            });
            Thread.sleep(3000);
            int atStart = written.get();
            TableMaintenance busy = port.enqueue(this.tenant, busyTable,
                    new TableMaintenance.Request(List.of("optimize"), null, 128), "live").block();
            TableMaintenance busyDone = await(port, busyTable, busy.id());
            int atEnd = written.get();
            stop.set(true);
            writer.join();
            report("optimize while written", busyDone);
            report("inserts committed before / during the maintenance / total", atStart + " / " + (atEnd - atStart) + " / " + written.get());
            assertThat(busyDone.state()).isEqualTo(TableMaintenance.State.SUCCEEDED);
            assertThat(one("graal_writer", "SELECT count(*) FROM iceberg.t_a." + busyTable)).isEqualTo(100 + written.get());

            // --- two optimize at once: what a lost commit race says -----------------------------------
            table(race, 30);
            CompletableFuture<String> first = CompletableFuture.supplyAsync(() -> optimize(race));
            CompletableFuture<String> second = CompletableFuture.supplyAsync(() -> optimize(race));
            report("race 1", first.join());
            report("race 2", second.join());

            // --- the read account ----------------------------------------------------------------------
            table(readonly, 10);
            for (String statement : List.of("ALTER TABLE iceberg.t_a." + readonly + " EXECUTE optimize",
                    "ALTER TABLE iceberg.t_a." + readonly + " EXECUTE expire_snapshots(retention_threshold => '7d')",
                    "ALTER TABLE iceberg.t_a." + readonly + " EXECUTE remove_orphan_files(retention_threshold => '7d')",
                    "INSERT INTO iceberg.t_a." + readonly + " VALUES (1, 'x')")) {
                String outcome;
                try {
                    sql("graal_reader", statement);
                    outcome = "ALLOWED";
                } catch (SQLException e) {
                    outcome = e.getMessage();
                }
                report("reader: " + statement, outcome);
            }
            report("reader: data files left of 10", one("graal_writer",
                    "SELECT count(*) FROM iceberg.t_a.\"" + readonly + "$files\" WHERE content = 0"));
        } finally {
            worker.destroy();
        }
    }

    private String optimize(String table) {
        try {
            sql("graal_writer", "ALTER TABLE iceberg.t_a." + table + " EXECUTE optimize");
            return "succeeded";
        } catch (SQLException e) {
            return e.getMessage();
        }
    }
}

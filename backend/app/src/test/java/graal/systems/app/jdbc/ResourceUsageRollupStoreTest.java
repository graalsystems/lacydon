// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.jdbc;

import graal.systems.app.liquibase.GraalMigrations;
import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Metric;
import graal.systems.system.Project;
import graal.systems.system.storage.job.jdbc.R2dbcMetricRepositoryAdapterImpl;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.core.io.DefaultResourceLoader;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The hourly aggregate of metered usage (workstream P2, 2026-10-19) against a real PostgreSQL migrated by
 * Liquibase (changelog {@code job-updates-1.20-resource-usage-hourly}): exact values at each
 * scope level (including two runs that do not share their readings), bounded hour, replayable upsert
 * without double counting, purge in bounded batches, mixed reading of fine-grained readings + aggregate without
 * double counting.
 *
 * <p>The studied hour, {@code H} = 2026-10-10 08:00 UTC, is 9 days old at read time
 * ({@link #NOW}): beyond the 7 days of fine-grained readings.</p>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ResourceUsageRollupStoreTest {

    private static final Instant NOW = Instant.parse("2026-10-19T12:00:00Z");
    private static final Instant H = Instant.parse("2026-10-10T08:00:00Z");
    private static final Instant BEFORE_H = Instant.parse("2026-10-10T07:00:00Z");
    private static ReplicaTestDatabase db;
    private static R2dbcMetricRepositoryAdapterImpl store;

    private static String row(String tenant, String type, String id, String project, String job, String pod, String at, long cpu, long memory) {
        return "('" + tenant + "', '" + type + "', '" + id + "', " + (project == null ? "null" : "'" + project + "'") + ", "
                + (job == null ? "null" : "'" + job + "'") + ", '" + pod + "', '" + at + "', " + cpu + ", " + memory + ")";
    }

    @BeforeAll
    static void migrate() throws Exception {
        db = ReplicaTestDatabase.create("usage_rollup");
        GraalMigrations migrations = new GraalMigrations(db.dataSource(), "graal", Map.of());
        migrations.setResourceLoader(new DefaultResourceLoader());
        migrations.afterPropertiesSet();
        store = new R2dbcMetricRepositoryAdapterImpl(db.newDatabaseClient(), Duration.ofSeconds(30), Duration.ofDays(7), () -> NOW);
        List<String> rows = List.of(
                // r1 (job j1, project p1): two pods at the first reading, one at the second.
                row("t-a", "run", "r1", "p1", "j1", "r1-a", "2026-10-10T08:00:00Z", 1000, 100),
                row("t-a", "run", "r1", "p1", "j1", "r1-b", "2026-10-10T08:00:00Z", 500, 50),
                row("t-a", "run", "r1", "p1", "j1", "r1-a", "2026-10-10T08:00:30Z", 1000, 100),
                // r2 (same job): starts when r1 ends — one shared reading, one of its own.
                row("t-a", "run", "r2", "p1", "j1", "r2-a", "2026-10-10T08:00:30Z", 2000, 200),
                row("t-a", "run", "r2", "p1", "j1", "r2-a", "2026-10-10T08:01:00Z", 2000, 200),
                // a workspace of the project, an endpoint without project.
                row("t-a", "workspace", "w1", "p1", null, "w1-a", "2026-10-10T08:01:00Z", 400, 1000),
                row("t-a", "endpoint", "e1", null, null, "e1-a", "2026-10-10T08:01:30Z", 100, 10),
                // another tenant, at the same instant.
                row("t-b", "run", "rb", "pb", "jb", "rb-a", "2026-10-10T08:00:00Z", 9000, 9),
                // outside hour H: just before, just after, and 4 days before the read.
                row("t-a", "run", "r1", "p1", "j1", "r1-a", "2026-10-10T07:59:30Z", 5, 1),
                row("t-a", "run", "r1", "p1", "j1", "r1-a", "2026-10-10T09:00:00Z", 7, 1),
                row("t-a", "run", "r1", "p1", "j1", "r1-a", "2026-10-15T10:00:00Z", 3000, 1048576));
        db.execute("insert into s_system.resource_usage(tenant_id, scope_type, scope_id, project_id, job_id, pod, at, cpu_millicores, memory_bytes) values "
                + String.join(", ", rows));
    }

    /** The aggregate rows of one hour: {@code tenant/kind/id -> samples,cpuSum,cpuMax,memSum,memMax}. */
    private static Map<String, String> hourly(Instant hour) throws Exception {
        Map<String, String> rows = new TreeMap<>();
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("select tenant_id, scope_kind, scope_id, samples, cpu_millicores_sum, cpu_millicores_max, "
                     + "memory_bytes_sum, memory_bytes_max from s_system.resource_usage_hourly where hour = '" + hour + "'")) {
            while (rs.next()) {
                rows.put(rs.getString(1) + "/" + rs.getString(2) + "/" + rs.getString(3),
                        rs.getInt(4) + "," + rs.getLong(5) + "," + rs.getLong(6) + "," + rs.getLong(7) + "," + rs.getLong(8));
            }
        }
        return rows;
    }

    private static long count(String sql) throws Exception {
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    @Test
    @Order(1)
    @DisplayName("one-hour rollup: exact at each level (run, workspace, endpoint, job, project, tenant), bounded to the hour; replayed, it rewrites without doubling")
    void rollUpIsExactBoundedAndReplayable() throws Exception {
        Map<String, String> expected = new TreeMap<>(Map.of(
                // samples, cpu sum, cpu peak, memory sum, memory peak — over the readings where the scope has a pod
                "t-a/run/r1", "2,2500,1500,250,150",
                "t-a/run/r2", "2,4000,2000,400,200",
                "t-a/workspace/w1", "1,400,400,1000,1000",
                "t-a/endpoint/e1", "1,100,100,10,10",
                // j1: 08:00:00 = 1500, 08:00:30 = 1000 + 2000, 08:01:00 = 2000 — three readings, not four
                "t-a/job/j1", "3,6500,3000,650,300",
                // p1: j1 + the workspace (08:01:00 = 2000 + 400); the endpoint without project is not in it
                "t-a/project/p1", "3,6900,3000,1650,1200",
                "t-a/tenant/", "4,7000,3000,1660,1200",
                "t-b/run/rb", "1,9000,9000,9,9",
                "t-b/job/jb", "1,9000,9000,9,9",
                "t-b/project/pb", "1,9000,9000,9,9"));
        expected.put("t-b/tenant/", "1,9000,9000,9,9");

        assertThat(store.rollUpHour(H.plusSeconds(1234)).block()).as("the hour is the one containing the instant").isEqualTo(11L);
        assertThat(hourly(H)).isEqualTo(expected);

        assertThat(store.rollUpHour(H).block()).isEqualTo(11L);
        assertThat(hourly(H)).as("replayed: rewritten identically, nothing is added up").isEqualTo(expected);
        assertThat(count("select count(*) from s_system.resource_usage_hourly")).isEqualTo(11);

        assertThat(store.rolledUpUntil().block()).isEqualTo(H.plus(Duration.ofHours(1)));
        assertThat(store.firstSampleSince(Instant.EPOCH).block()).isEqualTo(Instant.parse("2026-10-10T07:59:30Z"));
        assertThat(store.firstSampleSince(H.plus(Duration.ofHours(1))).block()).isEqualTo(Instant.parse("2026-10-10T09:00:00Z"));
        assertThat(store.firstSampleSince(NOW).blockOptional()).isEmpty();
    }

    private static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        return tenant;
    }

    private static Job job(String id) {
        Job job = new Job();
        job.setId(id);
        return job;
    }

    private static JobRun run(String id) {
        JobRun run = new JobRun();
        run.setId(id);
        return run;
    }

    private static Project project(String id) {
        Project project = new Project();
        project.setId(id);
        return project;
    }

    private static List<String> points(List<Metric> metrics) {
        List<String> points = new ArrayList<>();
        for (Metric metric : metrics) {
            points.add(metric.getAt() + "=" + metric.getValue() + (metric.getResolution() == null ? "" : " " + metric.getResolution()));
        }
        return points;
    }

    @Test
    @Order(2)
    @DisplayName("mixed read: the rollup before the cutoff (resolution=hour), the fine-grained readings after, without double counting; the bounded purge changes nothing")
    void mixedReadingThenBoundedPurge() throws Exception {
        store.rollUpHour(BEFORE_H).block();
        store.rollUpHour(H).block();
        Instant from = BEFORE_H;
        Instant to = Instant.parse("2026-10-16T00:00:00Z");

        // Cutoff = least(hour(NOW - 7 d), end of aggregate) = 09:00: 07:00 and 08:00 come from the aggregate,
        // the 09:00:00 reading and that of the 15th from the fine-grained readings (step of 987 s).
        List<String> run = points(store.getMetricsForRun(tenant("t-a"), job("j1"), run("r1"), null, "cpu", from, to).collectList().block());
        assertThat(run).containsExactly(
                "2026-10-10T07:00:00Z=0.005 hour",
                // 2500 / 2 readings: the average over r1's readings, not over the 120 steps of the hour
                "2026-10-10T08:00:00Z=1.25 hour",
                "2026-10-10T08:55:09Z=0.007",
                "2026-10-15T09:49:36Z=3.0");
        assertThat(points(store.getMetricsForRun(tenant("t-a"), job("j1"), run("r1"), null, "memory", from, to).collectList().block()))
                .last().isEqualTo("2026-10-15T09:49:36Z=1.0");

        assertThat(points(store.getMetricsForProject(tenant("t-a"), project("p1"), "cpu", H, H.plus(Duration.ofMinutes(30))).collectList().block()))
                .as("6900 / 3: the average of the sums per reading, as the fine-grained table gave it").containsExactly("2026-10-10T08:00:00Z=2.3 hour");
        assertThat(points(store.getMetricsForTenant(tenant("t-a"), "cpu", H, H.plus(Duration.ofMinutes(30))).collectList().block()))
                .containsExactly("2026-10-10T08:00:00Z=1.75 hour");
        assertThat(points(store.getMetricsForTenant(tenant("t-b"), "cpu", H, H.plus(Duration.ofMinutes(30))).collectList().block()))
                .as("isolated: the other tenant sees only itself").containsExactly("2026-10-10T08:00:00Z=9.0 hour");

        // Purge in batches of 2: 9 readings before 09:00 (1 at 07:59:30, 8 within H), the next 2 remain.
        assertThat(store.purgeSamplesBefore(H.plus(Duration.ofHours(1)), 2).block()).isEqualTo(2L);
        long purged = 2;
        for (long n = 2; n == 2; purged += n) {
            n = store.purgeSamplesBefore(H.plus(Duration.ofHours(1)), 2).block();
        }
        assertThat(purged).isEqualTo(9);
        assertThat(count("select count(*) from s_system.resource_usage")).isEqualTo(2);
        assertThat(points(store.getMetricsForRun(tenant("t-a"), job("j1"), run("r1"), null, "cpu", from, to).collectList().block()))
                .as("the purged readings were already read from the rollup").isEqualTo(run);

        // The 07:00 aggregate (4 rows: r1, j1, p1, tenant) is removed in batches of 1; H remains.
        assertThat(store.purgeHourlyBefore(H, 1).block()).isEqualTo(1L);
        assertThat(store.purgeHourlyBefore(H, 10).block()).isEqualTo(3L);
        assertThat(count("select count(*) from s_system.resource_usage_hourly where hour < '" + H + "'")).isZero();
        assertThat(count("select count(*) from s_system.resource_usage_hourly where hour = '" + H + "'")).isEqualTo(11);
    }
}

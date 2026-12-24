package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.system.adapter.UsagePeriodRepositoryAdapter.OpenResource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code s_system.usage_period} on a REAL PostgreSQL (changelog run as in production): the atomic
 * reservation of a period and the resources to close at the month change (2026-10-26).
 */
class UsagePeriodsOnPostgresTest {

    static final Instant NOV_1 = Instant.parse("2026-11-01T00:00:00Z");

    static ReplicaTestDatabase db;
    static R2dbcUsagePeriodRepositoryAdapterImpl a;
    static R2dbcUsagePeriodRepositoryAdapterImpl b;

    @BeforeAll
    static void base() throws Exception {
        db = ReplicaTestDatabase.create("usage_periods");
        db.migrate("s_system", "classpath:/db/changelog/db.changelog-job-master.xml");
        a = new R2dbcUsagePeriodRepositoryAdapterImpl(db.newDatabaseClient());
        b = new R2dbcUsagePeriodRepositoryAdapterImpl(db.newDatabaseClient());
    }

    /** A row of {@code table}: NOT NULL columns without a default receive a neutral value, {@code values} the rest. */
    static void insert(String table, Map<String, String> values) throws Exception {
        List<Map.Entry<String, String>> required = db.newDatabaseClient().sql("""
                        select column_name, data_type from information_schema.columns
                         where table_schema = 's_system' and table_name = :table and is_nullable = 'NO' and column_default is null
                        """)
                .bind("table", table)
                .map((row, meta) -> Map.entry(row.get("column_name", String.class), row.get("data_type", String.class)))
                .all().collectList().block();
        Map<String, String> columns = new LinkedHashMap<>();
        for (Map.Entry<String, String> column : required) {
            String type = column.getValue();
            columns.put(column.getKey(), type.startsWith("timestamp") ? "now()" : type.equals("boolean") ? "false"
                    : type.matches("integer|bigint|smallint|numeric|double precision|real") ? "0" : "'{}'");
        }
        columns.putAll(values);
        db.execute("insert into s_system." + table + " (" + String.join(", ", columns.keySet()) + ") values ("
                + String.join(", ", columns.values()) + ")");
    }

    static String id() {
        return "'" + UUID.randomUUID() + "'";
    }

    @Test
    @DisplayName("reservation: first → from the beginning; same bound → nothing; further → from the end of the previous one; backwards → nothing")
    void claimSemantics() {
        String resource = UUID.randomUUID().toString();
        assertThat(a.claim("t", "endpoint", resource, NOV_1).block()).isEqualTo(Optional.empty());
        assertThat(a.claim("t", "endpoint", resource, NOV_1).block()).as("already billed up to there").isNull();
        Instant nov15 = NOV_1.plus(Duration.ofDays(14));
        assertThat(b.claim("t", "endpoint", resource, nov15).block()).isEqualTo(Optional.of(NOV_1));
        assertThat(a.claim("t", "endpoint", resource, NOV_1).block()).as("a past bound re-bills nothing").isNull();
        assertThat(a.claim("t", "workspace", resource, NOV_1).block()).as("per resource kind").isEqualTo(Optional.empty());
    }

    @Test
    @DisplayName("two replicas, eight concurrent reservations of the same bound → only one wins; the month closing and a deletion share the period")
    void claimsAreAtomic() {
        String resource = UUID.randomUUID().toString();
        List<Optional<Instant>> wins = Flux.range(0, 8)
                .flatMap(i -> (i % 2 == 0 ? a : b).claim("t", "endpoint", resource, NOV_1).subscribeOn(Schedulers.boundedElastic()))
                .collectList().block(Duration.ofSeconds(30));
        assertThat(wins).containsExactly(Optional.empty());

        // Month closing (bound of December 1) and deletion on December 2, concurrent: each receives the
        // start of ITS period, never the same one.
        String raced = UUID.randomUUID().toString();
        a.claim("t", "stream", raced, NOV_1).block();
        Instant dec1 = Instant.parse("2026-12-01T00:00:00Z");
        Instant dec2 = Instant.parse("2026-12-02T00:00:00Z");
        List<Optional<Instant>> starts = Flux.merge(
                        a.claim("t", "stream", raced, dec1).subscribeOn(Schedulers.boundedElastic()),
                        b.claim("t", "stream", raced, dec2).subscribeOn(Schedulers.boundedElastic()))
                .collectList().block(Duration.ofSeconds(30));
        assertThat(starts).as("deletion first: it bills Nov→Dec 2 and the closing has nothing left; otherwise Nov→1st then 1st→2nd")
                .satisfiesAnyOf(
                        s -> assertThat(List.copyOf(s)).isEqualTo(List.of(Optional.of(NOV_1))),
                        s -> assertThat(new java.util.HashSet<>(s)).isEqualTo(java.util.Set.of(Optional.of(NOV_1), Optional.of(dec1))));
    }

    @Test
    @DisplayName("to close on November 1: what was running before and is not yet billed up to there; neither stopped, nor external, nor recent")
    void openResources() throws Exception {
        String tenant = "'open-" + UUID.randomUUID() + "'";
        String endpoint = id();
        insert("endpoint", Map.of("id", endpoint, "tenant_id", tenant, "project_id", "'p1'", "created", "timestamp '2026-10-10 00:00:00'"));
        String recent = id();
        insert("endpoint", Map.of("id", recent, "tenant_id", tenant, "project_id", "'p1'", "created", "timestamp '2026-11-01 00:00:01'"));
        String running = id();
        insert("workspace", Map.of("id", running, "tenant_id", tenant, "project_id", "'p2'", "created", "timestamp '2026-09-01 00:00:00'",
                "started", "timestamptz '2026-10-20 12:00:00+00'", "stopped", "false"));
        String restarted = id();
        insert("workspace", Map.of("id", restarted, "tenant_id", tenant, "created", "timestamp '2026-09-01 00:00:00'",
                "started", "timestamptz '2026-11-01 08:00:00+00'", "stopped", "false"));
        String stopped = id();
        insert("workspace", Map.of("id", stopped, "tenant_id", tenant, "created", "timestamp '2026-09-01 00:00:00'", "stopped", "true"));
        String managed = id();
        insert("stream", Map.of("id", managed, "tenant_id", tenant, "type", "'managed'", "created", "timestamp '2026-10-01 00:00:00'"));
        String external = id();
        insert("stream", Map.of("id", external, "tenant_id", tenant, "type", "'external'", "created", "timestamp '2026-10-01 00:00:00'"));
        String warehouse = id();
        insert("datawarehouse", Map.of("id", warehouse, "tenant_id", tenant, "type", "'managed'", "created", "timestamp '2026-10-01 00:00:00'"));
        String plain = tenant.replace("'", "");

        Map<String, String> open = open(plain);
        assertThat(open).containsOnlyKeys(unquote(endpoint), unquote(running), unquote(managed), unquote(warehouse));
        assertThat(open.get(unquote(endpoint))).isEqualTo("endpoint p1");
        assertThat(open.get(unquote(running))).isEqualTo("workspace p2");

        a.claim(plain, "endpoint", unquote(endpoint), NOV_1).block();
        a.claim(plain, "stream", unquote(managed), Instant.parse("2026-10-20T00:00:00Z")).block();
        assertThat(open(plain)).as("closed on the 1st: out; closed before (failed deletion): still to close")
                .containsOnlyKeys(unquote(running), unquote(managed), unquote(warehouse));
    }

    private static Map<String, String> open(String tenant) {
        return a.findOpenResources(NOV_1).filter(r -> r.tenantId().equals(tenant)).collectList().block().stream()
                .collect(Collectors.toMap(OpenResource::resourceId, r -> r.kind() + (r.projectId() == null ? "" : " " + r.projectId())));
    }

    private static String unquote(String id) {
        return id.replace("'", "");
    }
}

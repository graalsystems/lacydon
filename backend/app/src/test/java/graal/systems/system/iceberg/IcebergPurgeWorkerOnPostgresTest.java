package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.r2dbc.core.DatabaseClient;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The purge queue on a REAL PostgreSQL (changelog {@code job-updates-2026-11-12-iceberg-table-purge}) and the loop
 * that empties it (ADR 0117, #446): one purge per step, never two at once for a tenant (two "replicas"), a
 * failure is retried later, a refusal or too many failures abandon it.
 */
class IcebergPurgeWorkerOnPostgresTest {

    static ReplicaTestDatabase db;
    static DatabaseClient client;

    @BeforeAll
    static void base() throws Exception {
        db = ReplicaTestDatabase.create("iceberg_purge");
        db.migrate("s_system", "classpath:/db/changelog/db.changelog-job-master.xml");
        client = db.newDatabaseClient();
    }

    @BeforeEach
    void empty() throws Exception {
        db.execute("delete from s_system.iceberg_table_purge");
    }

    private static Map<String, Object> row(String id) {
        return client.sql("select * from s_system.iceberg_table_purge where id = :id").bind("id", id).fetch().one().block();
    }

    /** A purger whose S3 access is replaced: it returns what it is told to, or fails. */
    private static final class ScriptedPurger extends IcebergTablePurger {
        final List<String> purged = new CopyOnWriteArrayList<>();
        final AtomicInteger failures = new AtomicInteger();
        volatile RuntimeException next;

        ScriptedPurger() {
            super(IcebergPurgeSettings.defaults(), "lake", "", (b, r, d) -> {
                throw new AssertionError("no S3 access in this test");
            });
        }

        @Override
        public Result purge(String tenantId, String metadataLocation, String tableLocation, Progress progress) {
            RuntimeException e = this.next;
            if (e != null) {
                this.next = null;
                this.failures.incrementAndGet();
                throw e;
            }
            if (progress != null) {
                progress.deleted(7);
            }
            this.purged.add(tenantId + " " + tableLocation);
            return new Result(7, 1);
        }

        @Override
        public Result purgeTenant(String tenantId, String location, Instant before, Progress progress) {
            this.purged.add("all " + tenantId + " " + location + " " + before);
            return new Result(7, 1);
        }
    }

    private static IcebergPurgeSettings settings(int maxAttempts) {
        return new IcebergPurgeSettings(true, Duration.ofSeconds(5), 500, 500, Duration.ofMinutes(10), maxAttempts,
                IcebergPurgeSettings.Policy.ALLOWED);
    }

    @Test
    @DisplayName("queued, taken, erased: the row goes to done with its counts; nothing else to do afterwards")
    void queuedThenDone() {
        R2dbcIcebergPurgeStore store = new R2dbcIcebergPurgeStore(client);
        String id = store.enqueue("acme", "t_acme.ventes", "s3://lake/t_acme/ventes/metadata/3.metadata.json", "s3://lake/t_acme/ventes",
                "run j/r (u)", Instant.now()).block();
        ScriptedPurger purgeTables = new ScriptedPurger();
        IcebergPurgeWorker worker = new IcebergPurgeWorker(store, purgeTables, settings(5), () -> true);

        assertThat(worker.once().block()).extracting(IcebergPurgeStore.Purge::id).isEqualTo(id);
        Map<String, Object> r = row(id);
        assertThat(r.get("status")).isEqualTo("done");
        assertThat(r.get("deleted_objects")).isEqualTo(7L);
        assertThat(r.get("skipped_objects")).isEqualTo(1L);
        assertThat(r.get("lease_until")).isNull();
        assertThat(r.get("requested_by")).isEqualTo("run j/r (u)");
        assertThat(purgeTables.purged).containsExactly("acme s3://lake/t_acme/ventes");
        assertThat(worker.once().block()).isNull();
    }

    @Test
    @DisplayName("the row of a deleted tenant erases its whole prefix, as of the time it was asked")
    void wholeTenant() {
        R2dbcIcebergPurgeStore store = new R2dbcIcebergPurgeStore(client);
        Instant requested = Instant.parse("2026-10-05T10:11:12.345Z");
        String id = store.enqueue("acme", IcebergPurgeStore.WHOLE_TENANT, "s3://lake/t_acme/", "s3://lake/t_acme/", "tenant deletion",
                requested).block();
        ScriptedPurger purgeTables = new ScriptedPurger();
        IcebergPurgeWorker worker = new IcebergPurgeWorker(store, purgeTables, settings(5), () -> true);

        worker.once().block();

        assertThat(purgeTables.purged).containsExactly("all acme s3://lake/t_acme/ " + requested);
        assertThat(row(id).get("status")).isEqualTo("done");
        assertThat(row(id).get("deleted_objects")).isEqualTo(7L);
    }

    @Test
    @DisplayName("one tenant at a time: its second purge waits until the first is finished, another tenant's passes")
    void oneAtATimePerTenant() {
        R2dbcIcebergPurgeStore a = new R2dbcIcebergPurgeStore(client);
        R2dbcIcebergPurgeStore b = new R2dbcIcebergPurgeStore(db.newDatabaseClient());
        Instant t0 = Instant.now();
        a.enqueue("acme", "t_acme.un", "s3://lake/t_acme/un/m.json", "s3://lake/t_acme/un", null, t0.minusSeconds(3)).block();
        a.enqueue("acme", "t_acme.two", "s3://lake/t_acme/two/m.json", "s3://lake/t_acme/two", null, t0.minusSeconds(2)).block();
        a.enqueue("beta", "t_beta.three", "s3://lake/t_beta/three/m.json", "s3://lake/t_beta/three", null, t0.minusSeconds(1)).block();

        IcebergPurgeStore.Purge first = a.claim(t0, Duration.ofMinutes(10)).block();
        IcebergPurgeStore.Purge second = b.claim(t0, Duration.ofMinutes(10)).block();
        assertThat(first.table()).isEqualTo("t_acme.un");
        assertThat(second.table()).as("acme already has a purge in progress: the other replica takes beta's").isEqualTo("t_beta.three");
        assertThat(b.claim(t0, Duration.ofMinutes(10)).block()).isNull();

        a.complete(first.id(), t0, 1, 0).block();
        assertThat(b.claim(t0, Duration.ofMinutes(10)).block()).extracting(IcebergPurgeStore.Purge::table).isEqualTo("t_acme.two");
    }

    @Test
    @DisplayName("expired lease (dead replica): the purge is resumed; renewed lease: it is not")
    void expiredLeaseIsTakenOver() {
        R2dbcIcebergPurgeStore store = new R2dbcIcebergPurgeStore(client);
        Instant t0 = Instant.now();
        String id = store.enqueue("acme", "t_acme.x", "s3://lake/t_acme/x/m.json", "s3://lake/t_acme/x", null, t0).block();
        assertThat(store.claim(t0, Duration.ofMinutes(1)).block()).isNotNull();
        store.renew(id, t0.plusSeconds(50), Duration.ofMinutes(1), 42).block();
        assertThat(store.claim(t0.plusSeconds(70), Duration.ofMinutes(1)).block()).isNull();
        assertThat(row(id).get("deleted_objects")).isEqualTo(42L);
        IcebergPurgeStore.Purge again = store.claim(t0.plusSeconds(200), Duration.ofMinutes(1)).block();
        assertThat(again.id()).isEqualTo(id);
        assertThat(again.attempts()).isEqualTo(2);
    }

    @Test
    @DisplayName("transient failure: retried later; refusal or too many attempts: failed, and never retried again")
    void failures() {
        R2dbcIcebergPurgeStore store = new R2dbcIcebergPurgeStore(client);
        ScriptedPurger purgeTables = new ScriptedPurger();
        IcebergPurgeWorker worker = new IcebergPurgeWorker(store, purgeTables, settings(2), () -> true);
        String id = store.enqueue("acme", "t_acme.x", "s3://lake/t_acme/x/m.json", "s3://lake/t_acme/x", null, Instant.now()).block();

        purgeTables.next = new IllegalStateException("RGW unreachable");
        worker.once().block();
        Map<String, Object> r = row(id);
        assertThat(r.get("status")).isEqualTo("pending");
        assertThat((String) r.get("last_error")).contains("RGW unreachable");
        assertThat(worker.once().block()).as("deferred retry (1 min)").isNull();

        // Attempt 2 of 2: abandoned.
        client.sql("update s_system.iceberg_table_purge set next_attempt_at = now() - interval '1 second' where id = :id").bind("id", id)
                .fetch().rowsUpdated().block();
        purgeTables.next = new IllegalStateException("still unreachable");
        worker.once().block();
        assertThat(row(id).get("status")).isEqualTo("failed");
        client.sql("update s_system.iceberg_table_purge set next_attempt_at = now() - interval '1 second' where id = :id").bind("id", id)
                .fetch().rowsUpdated().block();
        assertThat(worker.once().block()).isNull();

        String refused = store.enqueue("acme", "t_acme.y", "s3://lake/t_other/y/m.json", "s3://lake/t_other/y", null, Instant.now()).block();
        purgeTables.next = new IcebergTablePurger.Refused("outside the tenant");
        worker.once().block();
        assertThat(row(refused).get("status")).as("refusal: terminal from the first attempt").isEqualTo("failed");
        assertThat(purgeTables.failures.get()).isEqualTo(3);
    }
}

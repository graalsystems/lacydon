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
 * La file des purges sur un VRAI PostgreSQL (changelog {@code job-updates-2026-11-12-iceberg-table-purge}) et la boucle
 * qui la vide (ADR 0117, #446) : une purge par pas, jamais deux à la fois pour un locataire (deux « répliques »), un
 * échec reprend plus tard, un refus ou trop d'échecs l'abandonnent.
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

    /** Un purgeur dont l'accès S3 est remplacé : il rend ce qu'on lui dit, ou échoue. */
    private static final class ScriptedPurger extends IcebergTablePurger {
        final List<String> purged = new CopyOnWriteArrayList<>();
        final AtomicInteger failures = new AtomicInteger();
        volatile RuntimeException next;

        ScriptedPurger() {
            super(IcebergPurgeSettings.defaults(), "lake", "", (b, r, d) -> {
                throw new AssertionError("pas d'accès S3 dans ce test");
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
    }

    private static IcebergPurgeSettings settings(int maxAttempts) {
        return new IcebergPurgeSettings(true, Duration.ofSeconds(5), 500, 500, Duration.ofMinutes(10), maxAttempts,
                IcebergPurgeSettings.Policy.ALLOWED);
    }

    @Test
    @DisplayName("en file, prise, effacée : la ligne passe done avec ses comptes ; rien d'autre à faire ensuite")
    void queuedThenDone() {
        R2dbcIcebergPurgeStore store = new R2dbcIcebergPurgeStore(client);
        String id = store.enqueue("acme", "t_acme.ventes", "s3://lake/t_acme/ventes/metadata/3.metadata.json", "s3://lake/t_acme/ventes",
                "run j/r (u)", Instant.now()).block();
        ScriptedPurger purger = new ScriptedPurger();
        IcebergPurgeWorker worker = new IcebergPurgeWorker(store, purger, settings(5), () -> true);

        assertThat(worker.once().block()).extracting(IcebergPurgeStore.Purge::id).isEqualTo(id);
        Map<String, Object> r = row(id);
        assertThat(r.get("status")).isEqualTo("done");
        assertThat(r.get("deleted_objects")).isEqualTo(7L);
        assertThat(r.get("skipped_objects")).isEqualTo(1L);
        assertThat(r.get("lease_until")).isNull();
        assertThat(r.get("requested_by")).isEqualTo("run j/r (u)");
        assertThat(purger.purged).containsExactly("acme s3://lake/t_acme/ventes");
        assertThat(worker.once().block()).isNull();
    }

    @Test
    @DisplayName("un locataire à la fois : sa deuxième purge attend que la première soit finie, celle d'un autre passe")
    void oneAtATimePerTenant() {
        R2dbcIcebergPurgeStore a = new R2dbcIcebergPurgeStore(client);
        R2dbcIcebergPurgeStore b = new R2dbcIcebergPurgeStore(db.newDatabaseClient());
        Instant t0 = Instant.now();
        a.enqueue("acme", "t_acme.un", "s3://lake/t_acme/un/m.json", "s3://lake/t_acme/un", null, t0.minusSeconds(3)).block();
        a.enqueue("acme", "t_acme.deux", "s3://lake/t_acme/deux/m.json", "s3://lake/t_acme/deux", null, t0.minusSeconds(2)).block();
        a.enqueue("beta", "t_beta.trois", "s3://lake/t_beta/trois/m.json", "s3://lake/t_beta/trois", null, t0.minusSeconds(1)).block();

        IcebergPurgeStore.Purge first = a.claim(t0, Duration.ofMinutes(10)).block();
        IcebergPurgeStore.Purge second = b.claim(t0, Duration.ofMinutes(10)).block();
        assertThat(first.table()).isEqualTo("t_acme.un");
        assertThat(second.table()).as("acme a déjà une purge en cours : l'autre réplique prend celle de beta").isEqualTo("t_beta.trois");
        assertThat(b.claim(t0, Duration.ofMinutes(10)).block()).isNull();

        a.complete(first.id(), t0, 1, 0).block();
        assertThat(b.claim(t0, Duration.ofMinutes(10)).block()).extracting(IcebergPurgeStore.Purge::table).isEqualTo("t_acme.deux");
    }

    @Test
    @DisplayName("bail échu (réplique morte) : la purge est reprise ; bail renouvelé : elle ne l'est pas")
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
    @DisplayName("échec transitoire : reprise plus tard ; refus ou trop de tentatives : failed, et plus jamais reprise")
    void failures() {
        R2dbcIcebergPurgeStore store = new R2dbcIcebergPurgeStore(client);
        ScriptedPurger purger = new ScriptedPurger();
        IcebergPurgeWorker worker = new IcebergPurgeWorker(store, purger, settings(2), () -> true);
        String id = store.enqueue("acme", "t_acme.x", "s3://lake/t_acme/x/m.json", "s3://lake/t_acme/x", null, Instant.now()).block();

        purger.next = new IllegalStateException("RGW injoignable");
        worker.once().block();
        Map<String, Object> r = row(id);
        assertThat(r.get("status")).isEqualTo("pending");
        assertThat((String) r.get("last_error")).contains("RGW injoignable");
        assertThat(worker.once().block()).as("reprise différée (1 min)").isNull();

        // Tentative 2 sur 2 : abandonnée.
        client.sql("update s_system.iceberg_table_purge set next_attempt_at = now() - interval '1 second' where id = :id").bind("id", id)
                .fetch().rowsUpdated().block();
        purger.next = new IllegalStateException("toujours injoignable");
        worker.once().block();
        assertThat(row(id).get("status")).isEqualTo("failed");
        client.sql("update s_system.iceberg_table_purge set next_attempt_at = now() - interval '1 second' where id = :id").bind("id", id)
                .fetch().rowsUpdated().block();
        assertThat(worker.once().block()).isNull();

        String refused = store.enqueue("acme", "t_acme.y", "s3://lake/t_other/y/m.json", "s3://lake/t_other/y", null, Instant.now()).block();
        purger.next = new IcebergTablePurger.Refused("hors du locataire");
        worker.once().block();
        assertThat(row(refused).get("status")).as("refus : terminal dès la première tentative").isEqualTo("failed");
        assertThat(purger.failures.get()).isEqualTo(3);
    }
}

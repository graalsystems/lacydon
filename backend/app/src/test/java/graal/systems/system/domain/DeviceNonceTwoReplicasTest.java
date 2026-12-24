package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SignatureAuthenticationToken;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.system.CryptoUtils;
import graal.systems.system.Device;
import graal.systems.system.storage.job.jdbc.R2dbcDeviceNonceRepositoryAdapterImpl;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.security.KeyPair;
import java.security.SecureRandom;
import java.security.Security;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static graal.systems.system.domain.DeviceRequestVerifierTest.BODY_SHA;
import static graal.systems.system.domain.DeviceRequestVerifierTest.signed;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Audit R3.6, debt 38: the nonce register of a device is SHARED. Two
 * {@link DeviceRequestVerifier} — two R2DBC pools, two adapters — on the SAME database, like
 * two pods; the {@code s_system} changelog played as in production.
 */
class DeviceNonceTwoReplicasTest {

    private static final Instant NOW = Instant.parse("2026-10-02T09:00:00Z");

    private static ReplicaTestDatabase db;
    private static final AtomicReference<Instant> clock = new AtomicReference<>(NOW);
    private static DeviceRequestVerifier a;
    private static DeviceRequestVerifier b;
    private static DatabaseClient reader;
    private static KeyPair keys;
    private static Device device;

    @BeforeAll
    static void base() throws Exception {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
        db = ReplicaTestDatabase.create("cluster_nonce");
        db.migrate("s_system", "classpath:/db/changelog/db.changelog-job-master.xml");
        a = new DeviceRequestVerifier(clock::get, Duration.ofMinutes(5), new R2dbcDeviceNonceRepositoryAdapterImpl(db.newDatabaseClient()));
        b = new DeviceRequestVerifier(clock::get, Duration.ofMinutes(5), new R2dbcDeviceNonceRepositoryAdapterImpl(db.newDatabaseClient()));
        reader = db.newDatabaseClient();
        keys = CryptoUtils.getKeyPairGenerator(new SecureRandom()).generateKeyPair();
        device = new Device();
        device.setId("device-r36");
        device.setPublicKey(keys.getPublic());
    }

    private static SignatureAuthenticationToken patch(String nonce) throws Exception {
        return signed(keys, "PATCH", "/api/v1/devices/device-r36", clock.get(), nonce, BODY_SHA);
    }

    /** The same capture, replayed: a new token (new HTTP request), the same bytes. */
    private static SignatureAuthenticationToken replay(SignatureAuthenticationToken t) {
        return new SignatureAuthenticationToken(t.getSignature(), t.getMethod(), t.getPath(), t.getTenant(),
                t.getDate(), t.getNonce(), t.getContentSha256());
    }

    @Test
    @DisplayName("a nonce accepted by A then replayed to B is REFUSED by B")
    void replayOnTheOtherReplicaIsRefused() throws Exception {
        SignatureAuthenticationToken first = patch("nonce-r36-00000000000001");
        assertThat(a.verify(device, first).block()).as("A accepts the fresh request").isEmpty();

        assertThat(b.verify(device, replay(first)).block())
                .as("B refuses the same replayed request")
                .hasValueSatisfying(r -> assertThat(r).contains("replayed"));
        assertThat(a.verify(device, replay(first)).block())
                .as("and A too")
                .hasValueSatisfying(r -> assertThat(r).contains("replayed"));
    }

    @Test
    @DisplayName("the same nonce presented at the same instant to both replicas: only one accepts it")
    void concurrentPresentationsOnlyOneWins() throws Exception {
        SignatureAuthenticationToken capture = patch("nonce-r36-00000000000002");
        List<Optional<String>> verdicts = Flux.range(0, 8)
                .flatMap(i -> (i % 2 == 0 ? a : b).verify(device, replay(capture)).subscribeOn(Schedulers.boundedElastic()))
                .collectList()
                .block(Duration.ofSeconds(30));
        assertThat(verdicts).hasSize(8);
        assertThat(verdicts.stream().filter(Optional::isEmpty).count()).as("accepted once, and only once").isEqualTo(1);
    }

    @Test
    @DisplayName("an invalid signature does not consume the nonce: the real request then passes on the other replica")
    void invalidSignatureDoesNotBurnTheNonce() throws Exception {
        SignatureAuthenticationToken good = patch("nonce-r36-00000000000003");
        SignatureAuthenticationToken forged = new SignatureAuthenticationToken(good.getSignature(), "GET", good.getPath(),
                good.getTenant(), good.getDate(), good.getNonce(), good.getContentSha256());
        assertThat(a.verify(device, forged).block()).hasValueSatisfying(r -> assertThat(r).contains("does not match"));
        assertThat(b.verify(device, good).block()).isEmpty();
    }

    @Test
    @DisplayName("purge: nonces older than twice the window disappear")
    void oldNoncesArePurged() throws Exception {
        assertThat(a.verify(device, patch("nonce-r36-00000000000004")).block()).isEmpty();
        long beforeValue = count();
        assertThat(beforeValue).isPositive();

        // Eleven minutes later (> 2 × 5 min), and more than a minute since the last purge.
        clock.set(NOW.plus(Duration.ofMinutes(11)));
        try {
            assertThat(a.verify(device, patch("nonce-r36-00000000000005")).block()).isEmpty();
            Long oldOnes = reader.sql("select count(*) as n from s_system.device_nonce where seen_at < :limit")
                    .bind("limit", java.time.LocalDateTime.ofInstant(NOW.plus(Duration.ofMinutes(1)), java.time.ZoneOffset.UTC))
                    .map((row, meta) -> row.get("n", Long.class)).one().block();
            assertThat(oldOnes).as("rows from before the window are purged").isZero();
            assertThat(count()).isEqualTo(1L);
        } finally {
            clock.set(NOW);
        }
    }

    private static long count() {
        return reader.sql("select count(*) as n from s_system.device_nonce")
                .map((row, meta) -> row.get("n", Long.class)).one().block();
    }
}

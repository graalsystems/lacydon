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
 * Audit R3.6, dette 38 : le registre des nonces d'un appareil est PARTAGÉ. Deux
 * {@link DeviceRequestVerifier} — deux pools R2DBC, deux adaptateurs — sur la MÊME base, comme
 * deux pods ; le changelog {@code s_system} joué tel qu'en production.
 */
class DeviceNonceTwoReplicasTest {

    private static final Instant NOW = Instant.parse("2026-10-02T09:00:00Z");

    private static ReplicaTestDatabase db;
    private static final AtomicReference<Instant> clock = new AtomicReference<>(NOW);
    private static DeviceRequestVerifier a;
    private static DeviceRequestVerifier b;
    private static DatabaseClient lecteur;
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
        lecteur = db.newDatabaseClient();
        keys = CryptoUtils.getKeyPairGenerator(new SecureRandom()).generateKeyPair();
        device = new Device();
        device.setId("device-r36");
        device.setPublicKey(keys.getPublic());
    }

    private static SignatureAuthenticationToken patch(String nonce) throws Exception {
        return signed(keys, "PATCH", "/api/v1/devices/device-r36", clock.get(), nonce, BODY_SHA);
    }

    /** La même capture, rejouée : un nouveau jeton (nouvelle requête HTTP), les mêmes octets. */
    private static SignatureAuthenticationToken replay(SignatureAuthenticationToken t) {
        return new SignatureAuthenticationToken(t.getSignature(), t.getMethod(), t.getPath(), t.getTenant(),
                t.getDate(), t.getNonce(), t.getContentSha256());
    }

    @Test
    @DisplayName("un nonce accepté par A puis rejoué vers B est REFUSÉ par B")
    void replayOnTheOtherReplicaIsRefused() throws Exception {
        SignatureAuthenticationToken first = patch("nonce-r36-00000000000001");
        assertThat(a.verify(device, first).block()).as("A accepte la requête fraîche").isEmpty();

        assertThat(b.verify(device, replay(first)).block())
                .as("B refuse la même requête rejouée")
                .hasValueSatisfying(r -> assertThat(r).contains("replayed"));
        assertThat(a.verify(device, replay(first)).block())
                .as("et A aussi")
                .hasValueSatisfying(r -> assertThat(r).contains("replayed"));
    }

    @Test
    @DisplayName("le même nonce présenté au même instant aux deux répliques : une seule l'accepte")
    void concurrentPresentationsOnlyOneWins() throws Exception {
        SignatureAuthenticationToken capture = patch("nonce-r36-00000000000002");
        List<Optional<String>> verdicts = Flux.range(0, 8)
                .flatMap(i -> (i % 2 == 0 ? a : b).verify(device, replay(capture)).subscribeOn(Schedulers.boundedElastic()))
                .collectList()
                .block(Duration.ofSeconds(30));
        assertThat(verdicts).hasSize(8);
        assertThat(verdicts.stream().filter(Optional::isEmpty).count()).as("acceptée une fois, et une seule").isEqualTo(1);
    }

    @Test
    @DisplayName("une signature invalide ne consomme pas le nonce : la vraie requête passe ensuite sur l'autre réplique")
    void invalidSignatureDoesNotBurnTheNonce() throws Exception {
        SignatureAuthenticationToken good = patch("nonce-r36-00000000000003");
        SignatureAuthenticationToken forged = new SignatureAuthenticationToken(good.getSignature(), "GET", good.getPath(),
                good.getTenant(), good.getDate(), good.getNonce(), good.getContentSha256());
        assertThat(a.verify(device, forged).block()).hasValueSatisfying(r -> assertThat(r).contains("does not match"));
        assertThat(b.verify(device, good).block()).isEmpty();
    }

    @Test
    @DisplayName("purge : les nonces plus vieux que deux fois la fenêtre disparaissent")
    void oldNoncesArePurged() throws Exception {
        assertThat(a.verify(device, patch("nonce-r36-00000000000004")).block()).isEmpty();
        long avant = count();
        assertThat(avant).isPositive();

        // Onze minutes plus tard (> 2 × 5 min), et plus d'une minute depuis la dernière purge.
        clock.set(NOW.plus(Duration.ofMinutes(11)));
        try {
            assertThat(a.verify(device, patch("nonce-r36-00000000000005")).block()).isEmpty();
            Long anciens = lecteur.sql("select count(*) as n from s_system.device_nonce where seen_at < :limite")
                    .bind("limite", java.time.LocalDateTime.ofInstant(NOW.plus(Duration.ofMinutes(1)), java.time.ZoneOffset.UTC))
                    .map((row, meta) -> row.get("n", Long.class)).one().block();
            assertThat(anciens).as("les lignes d'avant la fenêtre sont purgées").isZero();
            assertThat(count()).isEqualTo(1L);
        } finally {
            clock.set(NOW);
        }
    }

    private static long count() {
        return lecteur.sql("select count(*) as n from s_system.device_nonce")
                .map((row, meta) -> row.get("n", Long.class)).one().block();
    }
}

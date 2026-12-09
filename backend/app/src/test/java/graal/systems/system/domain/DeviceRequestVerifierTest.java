package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SignatureAuthenticationToken;
import graal.systems.system.CryptoUtils;
import graal.systems.system.Device;
import graal.systems.system.adapter.DeviceNonceRepositoryAdapter;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.security.Security;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0027 : la signature d'un appareil couvre la requête entière, dans une fenêtre de validité,
 * avec un nonce à usage unique. Le legacy signait {@code "<deviceId>\n"} — constante, rejouable
 * pour toujours et pour n'importe quel corps.
 */
class DeviceRequestVerifierTest {

    static final Instant NOW = Instant.parse("2026-09-30T12:00:00Z");
    static final String BODY_SHA = SignatureAuthenticationToken.sha256Hex("[{\"op\":\"replace\"}]".getBytes(StandardCharsets.UTF_8));

    private final AtomicReference<Instant> clock = new AtomicReference<>(NOW);
    private DeviceRequestVerifier verifier;
    private Device device;
    private KeyPair keys;

    @BeforeAll
    static void provider() {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        this.verifier = new DeviceRequestVerifier(this.clock::get, Duration.ofMinutes(5), memoryNonces());
        this.keys = CryptoUtils.getKeyPairGenerator(new SecureRandom()).generateKeyPair();
        this.device = new Device();
        this.device.setId("device-1");
        this.device.setPublicKey(this.keys.getPublic());
    }

    /**
     * Le registre en mémoire des tests unitaires — la même règle que la table : un couple
     * {@code (device, nonce)} ne passe qu'une fois. La table elle-même est éprouvée, à deux
     * instances, par {@code DeviceNonceTwoReplicasTest}.
     */
    static DeviceNonceRepositoryAdapter memoryNonces() {
        Set<String> seen = ConcurrentHashMap.newKeySet();
        return (deviceId, nonce, seenAt, purgeBefore) -> Mono.just(seen.add(deviceId + ":" + nonce));
    }

    private Optional<String> verify(Device device, SignatureAuthenticationToken token) {
        return this.verifier.verify(device, token).block();
    }

    /** Ce que fait l'agent : signe la chaîne canonique avec la clé privée reçue à l'enrôlement. */
    static SignatureAuthenticationToken signed(KeyPair keys, String method, String path, Instant at, String nonce, String bodySha) throws Exception {
        SignatureAuthenticationToken unsigned = new SignatureAuthenticationToken("x", method, path, "tenant-1",
                Long.toString(at.getEpochSecond()), nonce, bodySha);
        Signature signer = Signature.getInstance(CryptoUtils.SIGNATURE_ALGORITHM, CryptoUtils.BC_PROVIDER);
        signer.initSign(keys.getPrivate());
        signer.update(unsigned.canonicalPayload().getBytes(StandardCharsets.UTF_8));
        String signature = Base64.getEncoder().encodeToString(signer.sign());
        return new SignatureAuthenticationToken(signature, method, path, "tenant-1",
                Long.toString(at.getEpochSecond()), nonce, bodySha);
    }

    private SignatureAuthenticationToken patch(Instant at, String nonce) throws Exception {
        return signed(this.keys, "PATCH", "/api/v1/devices/device-1", at, nonce, BODY_SHA);
    }

    @Test
    @DisplayName("une requête fraîche, signée par l'appareil, est acceptée")
    void freshSignedRequestIsAccepted() throws Exception {
        assertThat(verify(this.device, patch(NOW, "nonce-0000000000000001"))).isEmpty();
    }

    @Test
    @DisplayName("REJEU : la même requête présentée deux fois est refusée la seconde fois")
    void replayIsRefused() throws Exception {
        SignatureAuthenticationToken first = patch(NOW, "nonce-0000000000000002");
        assertThat(verify(this.device, first)).isEmpty();
        // Une capture rejouée arrive dans une NOUVELLE requête, donc un nouveau jeton, mêmes octets.
        SignatureAuthenticationToken replay = new SignatureAuthenticationToken(first.getSignature(), first.getMethod(),
                first.getPath(), first.getTenant(), first.getDate(), first.getNonce(), first.getContentSha256());
        assertThat(verify(this.device, replay)).hasValueSatisfying(r -> assertThat(r).contains("replayed"));
    }

    @Test
    @DisplayName("la même requête relue DANS la même requête HTTP (GET puis PATCH du handler) n'est pas un rejeu")
    void sameTokenTwiceIsNotAReplay() throws Exception {
        SignatureAuthenticationToken token = patch(NOW, "nonce-0000000000000003");
        assertThat(verify(this.device, token)).isEmpty();
        assertThat(verify(this.device, token)).isEmpty();
    }

    @Test
    @DisplayName("hors de la fenêtre de validité (±5 min) : refusée, dans le passé comme dans le futur")
    void outsideTheWindowIsRefused() throws Exception {
        assertThat(verify(this.device, patch(NOW.minus(Duration.ofMinutes(6)), "nonce-0000000000000004")))
                .hasValueSatisfying(r -> assertThat(r).contains("validity window"));
        assertThat(verify(this.device, patch(NOW.plus(Duration.ofMinutes(6)), "nonce-0000000000000005")))
                .hasValueSatisfying(r -> assertThat(r).contains("validity window"));
        assertThat(verify(this.device, patch(NOW.minus(Duration.ofMinutes(4)), "nonce-0000000000000006"))).isEmpty();
    }

    @Test
    @DisplayName("la forme du legacy (signature de \"<id>\\n\", sans date ni nonce) est refusée")
    void legacySignatureIsRefused() throws Exception {
        Signature signer = Signature.getInstance(CryptoUtils.SIGNATURE_ALGORITHM, CryptoUtils.BC_PROVIDER);
        signer.initSign(this.keys.getPrivate());
        signer.update("device-1\n".getBytes(StandardCharsets.UTF_8));
        SignatureAuthenticationToken legacy = new SignatureAuthenticationToken(Base64.getEncoder().encodeToString(signer.sign()));
        assertThat(verify(this.device, legacy)).hasValueSatisfying(r -> assertThat(r).contains("legacy"));
    }

    @Test
    @DisplayName("la signature couvre la méthode, le chemin, le corps et le nonce : en changer un seul la casse")
    void everySignedElementMatters() throws Exception {
        SignatureAuthenticationToken good = patch(NOW, "nonce-0000000000000007");
        String date = good.getDate();
        // autre corps annoncé
        assertThat(verify(this.device, new SignatureAuthenticationToken(good.getSignature(), "PATCH",
                good.getPath(), "tenant-1", date, "nonce-0000000000000007", SignatureAuthenticationToken.EMPTY_BODY_SHA256)))
                .hasValueSatisfying(r -> assertThat(r).contains("does not match"));
        // autre méthode
        assertThat(verify(this.device, new SignatureAuthenticationToken(good.getSignature(), "GET",
                good.getPath(), "tenant-1", date, "nonce-0000000000000007", BODY_SHA)))
                .hasValueSatisfying(r -> assertThat(r).contains("does not match"));
        // autre nonce
        assertThat(verify(this.device, new SignatureAuthenticationToken(good.getSignature(), "PATCH",
                good.getPath(), "tenant-1", date, "nonce-0000000000000008", BODY_SHA)))
                .hasValueSatisfying(r -> assertThat(r).contains("does not match"));
        // la vraie passe encore : les refus ci-dessus n'ont pas « brûlé » son nonce
        assertThat(verify(this.device, good)).isEmpty();
    }

    @Test
    @DisplayName("un chemin qui désigne un autre appareil, une autre clé, un nonce mal formé : refusés")
    void otherDeviceOtherKeyBadNonce() throws Exception {
        assertThat(verify(this.device, signed(this.keys, "PATCH", "/api/v1/devices/device-2", NOW, "nonce-0000000000000009", BODY_SHA)))
                .hasValueSatisfying(r -> assertThat(r).contains("path"));
        KeyPair other = CryptoUtils.getKeyPairGenerator(new SecureRandom()).generateKeyPair();
        assertThat(verify(this.device, signed(other, "PATCH", "/api/v1/devices/device-1", NOW, "nonce-0000000000000010", BODY_SHA)))
                .hasValueSatisfying(r -> assertThat(r).contains("does not match"));
        assertThat(verify(this.device, patch(NOW, "court")))
                .hasValueSatisfying(r -> assertThat(r).contains("16 to 128"));
    }

    @Test
    @DisplayName("revue point 14 : X-Tenant modifié sous une signature valable → refusé")
    void tenantChangedUnderSignature() throws Exception {
        SignatureAuthenticationToken good = patch(NOW, "nonce-0000000000000020");
        SignatureAuthenticationToken autreLocataire = new SignatureAuthenticationToken(good.getSignature(), good.getMethod(), good.getPath(),
                "autre-locataire", good.getDate(), good.getNonce(), good.getContentSha256());
        assertThat(verify(this.device, autreLocataire)).hasValueSatisfying(r -> assertThat(r).contains("does not match"));
    }

    @Test
    @DisplayName("revue point 8 : une requête signée qui porte une query est refusée (la query n'est pas signée)")
    void queryIsRefused() throws Exception {
        SignatureAuthenticationToken withQuery = signed(this.keys, "GET", "/api/v1/devices/device-1?attribute=target", NOW,
                "nonce-0000000000000021", SignatureAuthenticationToken.EMPTY_BODY_SHA256);
        assertThat(verify(this.device, withQuery)).hasValueSatisfying(r -> assertThat(r).contains("path"));
    }
}

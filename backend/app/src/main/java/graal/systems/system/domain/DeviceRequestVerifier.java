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
import graal.systems.core.date.InstantFactory;
import graal.systems.system.CryptoUtils;
import graal.systems.system.Device;
import graal.systems.system.adapter.DeviceNonceRepositoryAdapter;
import lombok.extern.slf4j.Slf4j;
import org.bouncycastle.util.encoders.Base64;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Verifies a device's SIGNED request (ADR 0027): ECDSA signature of the whole request,
 * validity window of the date, single-use nonce.
 *
 * <h2>Why</h2>
 * <p>The legacy verified a signature of {@code "<deviceId>\n"}: the same for every request
 * of the device, forever, whatever the body. Captured once, it allowed
 * rewriting the device's {@code target.kubeconfig} — hence sending its runs, with the Secret of
 * each run (ADR 0025), to a cluster chosen by the attacker.</p>
 *
 * <h2>What is refused</h2>
 * <ul>
 *   <li>the legacy form (without {@code X-Graal-Date} or {@code X-Graal-Nonce});</li>
 *   <li>a date outside {@code now ± graal.devices.signature.max-skew} (default 5 min);</li>
 *   <li>a nonce already seen for this device during the window (it is retained for twice the
 *       window: beyond that, the date alone refuses it);</li>
 *   <li>a path that does not designate THIS device;</li>
 *   <li>a signature that does not cover exactly {@link SignatureAuthenticationToken#canonicalPayload()}.</li>
 * </ul>
 *
 * <h2>The nonce registry is SHARED (audit R3.6, debt 38 closed)</h2>
 * <p>It was IN MEMORY (Guava cache), local to the process: with two replicas, a request replayed
 * within the window to the OTHER replica passed. It is in the database ({@link DeviceNonceRepositoryAdapter},
 * {@code s_system.device_nonce}, unique key {@code (device_id, nonce)}, conditional insert):
 * the refusal holds for the whole fleet.</p>
 */
@Slf4j
@Component
public class DeviceRequestVerifier {

    static final Pattern NONCE = Pattern.compile("[A-Za-z0-9_-]{16,128}");

    private final InstantFactory instantFactory;
    private final Duration maxSkew;
    private final DeviceNonceRepositoryAdapter nonces;

    public DeviceRequestVerifier(InstantFactory instantFactory,
                                 @Value("${graal.devices.signature.max-skew:PT5M}") Duration maxSkew,
                                 DeviceNonceRepositoryAdapter nonces) {
        this.instantFactory = instantFactory;
        this.maxSkew = maxSkew;
        this.nonces = nonces;
    }

    /**
     * @return the reason for the refusal, or empty if the request really is the device's, fresh and
     * never seen. An accepted request is marked ({@link SignatureAuthenticationToken#markVerifiedFor}):
     * reading it again within the SAME request does not make it pass for a replay.
     */
    public Mono<Optional<String>> verify(Device device, SignatureAuthenticationToken token) {
        if (device != null && device.getId() != null && token.isVerifiedFor(device.getId())) {
            return Mono.just(Optional.empty());
        }
        Optional<String> refusal = check(device, token);
        if (refusal.isPresent()) {
            return Mono.just(refusal);
        }
        // The nonce is consumed only AFTER a valid signature: a third party without the key can neither
        // fill the registry nor "burn" the device's nonces.
        Instant now = this.instantFactory.now();
        return this.nonces.claim(device.getId(), token.getNonce(), now, now.minus(this.maxSkew.multipliedBy(2)))
                .map(fresh -> {
                    if (!fresh) {
                        log.warn("Replay refused: nonce already presented for device {}", device.getId());
                        return Optional.of("replayed request: nonce already used");
                    }
                    token.markVerifiedFor(device.getId());
                    return Optional.<String>empty();
                });
    }

    /** Everything that can be checked without the registry: form, path, window, nonce format, signature. */
    private Optional<String> check(Device device, SignatureAuthenticationToken token) {
        if (device == null || device.getId() == null) {
            return Optional.of("unknown device");
        }
        if (!token.isComplete()) {
            return Optional.of("legacy signature refused: headers " + SignatureAuthenticationToken.DATE_HEADER
                    + " and " + SignatureAuthenticationToken.NONCE_HEADER + " are required (ADR 0027)");
        }
        if (device.getPublicKey() == null) {
            return Optional.of("device has no public key");
        }
        String expectedPath = "/api/v1/devices/" + device.getId();
        if (!expectedPath.equals(token.getPath())) {
            return Optional.of("signed path does not designate this device");
        }
        Instant signedAt;
        try {
            signedAt = Instant.ofEpochSecond(Long.parseLong(token.getDate().trim()));
        } catch (RuntimeException e) {
            return Optional.of(SignatureAuthenticationToken.DATE_HEADER + " must be a number of seconds since the Unix epoch");
        }
        Instant now = this.instantFactory.now();
        if (Duration.between(signedAt, now).abs().compareTo(this.maxSkew) > 0) {
            return Optional.of("signature outside the validity window (" + this.maxSkew + ")");
        }
        if (!NONCE.matcher(token.getNonce()).matches()) {
            return Optional.of(SignatureAuthenticationToken.NONCE_HEADER + " must be 16 to 128 characters [A-Za-z0-9_-]");
        }
        try {
            Signature verifier = Signature.getInstance(CryptoUtils.SIGNATURE_ALGORITHM, CryptoUtils.BOUNCY_CASTLE);
            verifier.initVerify(device.getPublicKey());
            verifier.update(token.canonicalPayload().getBytes(StandardCharsets.UTF_8));
            if (!verifier.verify(Base64.decode(token.getSignature()))) {
                return Optional.of("signature does not match the request");
            }
        } catch (GeneralSecurityException | RuntimeException e) {
            // Unreadable Base64, malformed DER: a refusal, not a 500.
            log.debug("Device signature unreadable for {}: {}", device.getId(), e.getMessage());
            return Optional.of("signature does not match the request");
        }
        return Optional.empty();
    }
}

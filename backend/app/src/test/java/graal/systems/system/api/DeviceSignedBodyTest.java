package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SignatureAuthenticationToken;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Security review of 2026-10-01, item 14: the body of a signed PATCH must be the one whose
 * digest was signed — missing or wrong digest: refusal.
 */
class DeviceSignedBodyTest {

    private static final byte[] BODY = "[{\"op\":\"replace\",\"path\":\"/name\",\"value\":\"x\"}]".getBytes(StandardCharsets.UTF_8);

    private static SignatureAuthenticationToken token(String contentSha256) {
        return new SignatureAuthenticationToken("c2ln", "PATCH", "/api/v1/devices/d1", "t", "1", "nonce-0000000000000001", contentSha256);
    }

    @Test
    @DisplayName("correct digest: accepted")
    void matchingBody() {
        assertThat(DeviceHandler.signedBodyViolation(token(SignatureAuthenticationToken.sha256Hex(BODY)), BODY)).isEmpty();
    }

    @Test
    @DisplayName("digest absent on a signed PATCH: refused")
    void missingDigest() {
        assertThat(DeviceHandler.signedBodyViolation(token(null), BODY)).hasValueSatisfying(r -> assertThat(r).contains("required"));
    }

    @Test
    @DisplayName("digest of ANOTHER body (the substituted kubeconfig): refused")
    void wrongDigest() {
        byte[] another = "[{\"op\":\"add\",\"path\":\"/target\",\"value\":{}}]".getBytes(StandardCharsets.UTF_8);
        assertThat(DeviceHandler.signedBodyViolation(token(SignatureAuthenticationToken.sha256Hex(BODY)), another))
                .hasValueSatisfying(r -> assertThat(r).contains("does not match"));
        assertThat(DeviceHandler.signedBodyViolation(token(SignatureAuthenticationToken.EMPTY_BODY_SHA256), BODY)).isPresent();
    }
}

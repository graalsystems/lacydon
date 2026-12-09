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
 * Revue sécurité du 2026-10-01, point 14 : le corps d'un PATCH signé doit être celui dont
 * l'empreinte a été signée — empreinte absente ou fausse : refus.
 */
class DeviceSignedBodyTest {

    private static final byte[] BODY = "[{\"op\":\"replace\",\"path\":\"/name\",\"value\":\"x\"}]".getBytes(StandardCharsets.UTF_8);

    private static SignatureAuthenticationToken token(String contentSha256) {
        return new SignatureAuthenticationToken("c2ln", "PATCH", "/api/v1/devices/d1", "t", "1", "nonce-0000000000000001", contentSha256);
    }

    @Test
    @DisplayName("empreinte juste : accepté")
    void matchingBody() {
        assertThat(DeviceHandler.signedBodyViolation(token(SignatureAuthenticationToken.sha256Hex(BODY)), BODY)).isEmpty();
    }

    @Test
    @DisplayName("empreinte absente sur un PATCH signé : refusé")
    void missingDigest() {
        assertThat(DeviceHandler.signedBodyViolation(token(null), BODY)).hasValueSatisfying(r -> assertThat(r).contains("required"));
    }

    @Test
    @DisplayName("empreinte d'un AUTRE corps (le kubeconfig substitué) : refusé")
    void wrongDigest() {
        byte[] autre = "[{\"op\":\"add\",\"path\":\"/target\",\"value\":{}}]".getBytes(StandardCharsets.UTF_8);
        assertThat(DeviceHandler.signedBodyViolation(token(SignatureAuthenticationToken.sha256Hex(BODY)), autre))
                .hasValueSatisfying(r -> assertThat(r).contains("does not match"));
        assertThat(DeviceHandler.signedBodyViolation(token(SignatureAuthenticationToken.EMPTY_BODY_SHA256), BODY)).isPresent();
    }
}

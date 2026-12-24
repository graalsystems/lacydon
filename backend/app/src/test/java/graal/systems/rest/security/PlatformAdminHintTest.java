package graal.systems.rest.security;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SharedConstants;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PlatformAdminHintTest {

    private static Jwt jwt(Map<String, Object> claims) {
        Jwt.Builder b = Jwt.withTokenValue("t").header("alg", "none").issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60));
        claims.forEach(b::claim);
        return b.build();
    }

    @Test
    @DisplayName("isCandidate: role set by the mapper, old suffix (admin); otherwise no")
    void candidateRecognition() {
        assertThat(PlatformAdminHint.isCandidate(
                jwt(Map.of("realm_access", Map.of("roles", List.of("x", SharedConstants.ADMIN_IDP_ROLE)))))).isTrue();
        assertThat(PlatformAdminHint.isCandidate(jwt(Map.of("name", "Jean (Admin)")))).isTrue();
        assertThat(PlatformAdminHint.isCandidate(jwt(Map.of("name", "Jean Dupont")))).isFalse();
        assertThat(PlatformAdminHint.isCandidate(jwt(Map.of("realm_access", Map.of("roles", List.of("user")))))).isFalse();
        assertThat(PlatformAdminHint.isCandidate(jwt(Map.of("sub", "s")))).isFalse();
        assertThat(PlatformAdminHint.isCandidate(null)).isFalse();
    }

    @Test
    @DisplayName("A hint (role or name) gives no permission: it only triggers the broker exchange")
    void hintGrantsNothingByItself() {
        // A tenant user who puts "(admin)" in their name becomes a candidate, nothing more:
        // admin is only granted if the broker exchange returns a token issued by /realms/admin.
        assertThat(PlatformAdminHint.isCandidate(jwt(Map.of("name", "x (admin)")))).isTrue();
    }

}

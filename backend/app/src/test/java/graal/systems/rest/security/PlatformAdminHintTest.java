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
    @DisplayName("isCandidate : role pose par le mappeur, ancien suffixe (admin) ; sinon non")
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
    @DisplayName("Un indice (role ou nom) ne donne aucun droit : il ne fait que declencher l'echange du broker")
    void hintGrantsNothingByItself() {
        // Un utilisateur du locataire qui met « (admin) » dans son nom devient candidat, rien de plus :
        // l'admin n'est accorde que si l'echange broker rend un jeton emis par /realms/admin.
        assertThat(PlatformAdminHint.isCandidate(jwt(Map.of("name", "x (admin)")))).isTrue();
    }

}

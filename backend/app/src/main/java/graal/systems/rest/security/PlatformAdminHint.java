package graal.systems.rest.security;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SharedConstants;
import org.springframework.security.oauth2.jwt.Jwt;

import java.util.Map;

/**
 * Indice d'un administrateur plateforme federe dans un realm de locataire : le role pose par le mappeur
 * d'IdP {@code graal-platform-admin}, ou (realms non encore rapproches) l'ancien suffixe {@code (admin)}
 * du nom. Les deux sont controlables par le locataire : ils ne servent QU'A decider de faire l'echange
 * de jeton du broker, qui est la preuve (emetteur {@code /realms/admin}).
 */
final class PlatformAdminHint {

    private PlatformAdminHint() {
    }

    static boolean isCandidate(Jwt jwt) {
        if (jwt == null) {
            return false;
        }
        if (jwt.getClaim("realm_access") instanceof Map<?, ?> access
                && access.get("roles") instanceof Iterable<?> roles) {
            for (Object role : roles) {
                if (SharedConstants.ADMIN_IDP_ROLE.equals(role)) {
                    return true;
                }
            }
        }
        String name = jwt.getClaimAsString("name");
        return name != null && name.toLowerCase().contains("(admin)");
    }
}

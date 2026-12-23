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
 * Hint of a platform administrator federated into a tenant realm: the role set by the IdP
 * mapper {@code graal-platform-admin}, or (realms not yet reconciled) the old {@code (admin)}
 * suffix of the name. Both are controllable by the tenant: they serve ONLY to decide to do the
 * broker token exchange, which is the proof (issuer {@code /realms/admin}).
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

package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

public interface SharedConstants {
    String ADMIN_TENANT = "graal-admin";
    String ADMIN_REALM = "admin";
    String ADMIN_REALM_FULL = "realms/" + ADMIN_REALM;

    /**
     * Alias of the identity provider set by {@code graal-api} in each tenant realm, which
     * points to the platform realm. It is this, and this alone, that Keycloak uses in
     * {@code /realms/<realm>/broker/<alias>/token}.
     *
     * <p>S3: provisioning created the alias {@code admin} with the <em>display name</em>
     * {@code keycloak-admin}, and the authentication resolver went looking for
     * {@code /broker/keycloak-admin/token}. Keycloak routes on the alias, not on the display
     * name: the call answered 404, silently, and the "platform administrator" elevation
     * in a tenant realm could therefore never work. A single constant
     * now, quoted on both sides.</p>
     */
    String ADMIN_IDP_ALIAS = "admin";

    /**
     * Realm role set by an IdP mapper ("hardcoded role", FORCE on each login) on every
     * user federated from the realm {@link #ADMIN_REALM}: it appears in {@code realm_access.roles}
     * of the tenant token. It is a HINT (a tenant administrator can also assign it by
     * hand); the proof remains the broker token exchange, on the server side.
     */
    String ADMIN_IDP_ROLE = "graal-platform-admin";
}

package graal.systems.tenant.identity.keycloak;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SharedConstants;
import jakarta.ws.rs.NotFoundException;
import org.keycloak.admin.client.resource.IdentityProviderResource;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.IdentityProviderMapperRepresentation;
import org.keycloak.representations.idm.IdentityProviderRepresentation;
import org.keycloak.representations.idm.RoleRepresentation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * "Platform administrator" federation of a tenant realm.
 *
 * <p>Two halves:</p>
 * <ul>
 *   <li>{@link #ensure} (write, IDEMPOTENT): the {@link SharedConstants#ADMIN_IDP_ROLE} role and the
 *   IdP mapper that puts it on every user federated from the {@code admin} realm (FORCE: redone at
 *   each login). Called at tenant creation AND by {@link PlatformAdminFederationSync} on
 *   existing realms;</li>
 *   <li>{@code PlatformAdminHint} (rest side) reads the hint; the proof remains the broker's token
 *   exchange.</li>
 * </ul>
 */
public final class PlatformAdminFederation {

    public static final String MAPPER_NAME = "graal-platform-admin";

    /** The upstream client of the {@code admin} realm (deploy/keycloak/realm-export.admin.json). */
    public static final String DEFAULT_BROKER_CLIENT_ID = "graal-broker";

    private PlatformAdminFederation() {
    }

    /**
     * Where the {@code admin} IdP of a tenant realm goes to find the {@code admin} realm.
     *
     * <p>IdPs set up until 2026-11-03 had NEITHER URL NOR {@code clientId} (the Infisical key
     * {@code KEYCLOAK_FEDERATED_CLIENT_ID} does not exist, and Keycloak discards an empty value): the
     * "Platform administrator" button returned "Could not send authentication request to identity
     * provider" ({@code IllegalArgumentException: Param was null}).</p>
     *
     * <p>The browser follows {@code authorizationUrl} and {@code logoutUrl}: public URL. Keycloak itself
     * calls {@code tokenUrl}, {@code jwksUrl} and {@code userInfoUrl}: internal service URL, the Keycloak
     * pod has no egress to the public ingress (measured in prod on 2026-11-03). The {@code issuer} stays
     * public: {@code KC_HOSTNAME} is a full URL, the {@code iss} does not depend on the route.</p>
     *
     * @param publicBase      {@code keycloak.auth-endpoint}; empty ⇒ no URL set or repaired
     * @param backchannelBase {@code keycloak.backchannel-endpoint}; empty ⇒ {@code publicBase}
     * @param clientId        {@code keycloak.federated-client-id}; empty ⇒ {@link #DEFAULT_BROKER_CLIENT_ID}
     * @param clientSecret    {@code keycloak.federated-client-secret}; empty ⇒ the existing secret is kept
     */
    public record Endpoints(String publicBase, String backchannelBase, String clientId, String clientSecret) {

        public static final Endpoints NONE = new Endpoints("", "", "", "");

        /** The OIDC configuration keys that must be exactly this (secret excluded). */
        Map<String, String> expected() {
            Map<String, String> config = new LinkedHashMap<>();
            config.put("clientId", isBlank(clientId) ? DEFAULT_BROKER_CLIENT_ID : clientId);
            config.put("clientAuthMethod", "client_secret_post");
            config.put("syncMode", "IMPORT");
            config.put("useJwksUrl", "true");
            config.put("validateSignature", "true");
            config.put("pkceEnabled", "true");
            config.put("pkceMethod", "S256");
            config.put("defaultScope", "openid profile email");
            if (!isBlank(publicBase)) {
                // Configuration URLs, not an administrator check (PlatformAdministratorOnlyTest).
                String front = "%s/realms/%s".formatted(trim(publicBase), SharedConstants.ADMIN_REALM);
                String back = "%s/realms/%s".formatted(trim(isBlank(backchannelBase) ? publicBase : backchannelBase), SharedConstants.ADMIN_REALM);
                config.put("issuer", front);
                config.put("authorizationUrl", front + "/protocol/openid-connect/auth");
                config.put("logoutUrl", front + "/protocol/openid-connect/logout");
                config.put("tokenUrl", back + "/protocol/openid-connect/token");
                config.put("jwksUrl", back + "/protocol/openid-connect/certs");
                config.put("userInfoUrl", back + "/protocol/openid-connect/userinfo");
            }
            return config;
        }

        /** The complete configuration of a new IdP. */
        public Map<String, String> config() {
            Map<String, String> config = new HashMap<>(expected());
            if (!isBlank(clientSecret)) {
                config.put("clientSecret", clientSecret);
            }
            return config;
        }

        private static boolean isBlank(String s) {
            return s == null || s.isBlank();
        }

        private static String trim(String base) {
            return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        }
    }

    /** {@link #ensure(RealmResource, Endpoints)} without repairing the IdP configuration. */
    public static List<String> ensure(RealmResource realm) {
        return ensure(realm, Endpoints.NONE);
    }

    /**
     * Sets up what is missing. Returns the changes made; empty if the realm does not have the {@code admin} IdP.
     * With {@code endpoints} set, also puts the IdP's OIDC configuration back in order.
     */
    public static List<String> ensure(RealmResource realm, Endpoints endpoints) {
        List<String> changes = new ArrayList<>();
        IdentityProviderResource idp = realm.identityProviders().get(SharedConstants.ADMIN_IDP_ALIAS);
        IdentityProviderRepresentation current;
        try {
            current = idp.toRepresentation();
            if (current == null) {
                return changes;
            }
        } catch (NotFoundException e) {
            return changes;
        }
        if (!isBlankBase(endpoints)) {
            Map<String, String> config = current.getConfig() == null ? new HashMap<>() : new HashMap<>(current.getConfig());
            List<String> drift = endpoints.expected().entrySet().stream()
                    .filter(e -> !e.getValue().equals(config.get(e.getKey())))
                    .map(Map.Entry::getKey)
                    .toList();
            if (!drift.isEmpty()) {
                config.putAll(endpoints.config());
                current.setConfig(config);
                idp.update(current);
                changes.add("configuration IdP " + drift);
            }
        }
        boolean roleExists = realm.roles().list().stream()
                .anyMatch(r -> SharedConstants.ADMIN_IDP_ROLE.equals(r.getName()));
        if (!roleExists) {
            RoleRepresentation role = new RoleRepresentation();
            role.setName(SharedConstants.ADMIN_IDP_ROLE);
            role.setDescription("Federated from the platform realm (hint, verified by the broker)");
            realm.roles().create(role);
            changes.add("role " + SharedConstants.ADMIN_IDP_ROLE);
        }
        List<IdentityProviderMapperRepresentation> mappers = idp.getMappers();
        if (mappers == null || mappers.stream().noneMatch(m -> MAPPER_NAME.equals(m.getName()))) {
            IdentityProviderMapperRepresentation mapper = new IdentityProviderMapperRepresentation();
            mapper.setName(MAPPER_NAME);
            mapper.setIdentityProviderAlias(SharedConstants.ADMIN_IDP_ALIAS);
            mapper.setIdentityProviderMapper("oidc-hardcoded-role-idp-mapper");
            mapper.setConfig(Map.of("role", SharedConstants.ADMIN_IDP_ROLE, "syncMode", "FORCE"));
            idp.addMapper(mapper);
            changes.add("mapper " + MAPPER_NAME);
        }
        return changes;
    }

    private static boolean isBlankBase(Endpoints endpoints) {
        return endpoints == null || endpoints.publicBase() == null || endpoints.publicBase().isBlank();
    }
}

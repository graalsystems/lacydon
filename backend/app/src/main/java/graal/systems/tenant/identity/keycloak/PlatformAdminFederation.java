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
 * Federation « administrateur plateforme » d'un realm de locataire.
 *
 * <p>Deux moities :</p>
 * <ul>
 *   <li>{@link #ensure} (ecriture, IDEMPOTENTE) : le role {@link SharedConstants#ADMIN_IDP_ROLE} et le
 *   mappeur d'IdP qui le pose sur tout utilisateur federe depuis le realm {@code admin} (FORCE : refait a
 *   chaque connexion). Appelee a la creation du locataire ET par {@link PlatformAdminFederationSync} sur
 *   les realms existants ;</li>
 *   <li>{@code PlatformAdminHint} (cote rest) lit l'indice ; la preuve reste l'echange de jeton du broker.</li>
 * </ul>
 */
public final class PlatformAdminFederation {

    public static final String MAPPER_NAME = "graal-platform-admin";

    /** Le client amont du realm {@code admin} (deploy/keycloak/realm-export.admin.json). */
    public static final String DEFAULT_BROKER_CLIENT_ID = "graal-broker";

    private PlatformAdminFederation() {
    }

    /**
     * Ou l'IdP {@code admin} d'un realm de locataire va chercher le realm {@code admin}.
     *
     * <p>Les IdP poses jusqu'au 2026-11-03 n'avaient NI URL NI {@code clientId} (la cle Infisical
     * {@code KEYCLOAK_FEDERATED_CLIENT_ID} n'existe pas, et Keycloak ecarte une valeur vide) : le bouton
     * « Administrateur de la plateforme » rendait « Could not send authentication request to identity
     * provider » ({@code IllegalArgumentException: Param was null}).</p>
     *
     * <p>Le navigateur suit {@code authorizationUrl} et {@code logoutUrl} : URL publique. Keycloak appelle
     * lui-meme {@code tokenUrl}, {@code jwksUrl} et {@code userInfoUrl} : URL de service interne, le pod
     * Keycloak n'a pas d'egress vers l'ingress public (mesure en prod le 2026-11-03). L'{@code issuer} reste
     * public : {@code KC_HOSTNAME} est une URL complete, l'{@code iss} ne depend pas du trajet.</p>
     *
     * @param publicBase      {@code keycloak.auth-endpoint} ; vide ⇒ aucune URL posee ni reparee
     * @param backchannelBase {@code keycloak.backchannel-endpoint} ; vide ⇒ {@code publicBase}
     * @param clientId        {@code keycloak.federated-client-id} ; vide ⇒ {@link #DEFAULT_BROKER_CLIENT_ID}
     * @param clientSecret    {@code keycloak.federated-client-secret} ; vide ⇒ le secret en place est garde
     */
    public record Endpoints(String publicBase, String backchannelBase, String clientId, String clientSecret) {

        public static final Endpoints NONE = new Endpoints("", "", "", "");

        /** Les cles de configuration OIDC qui doivent valoir exactement ceci (secret exclu). */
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
                // Des URL de configuration, pas un controle d'administrateur (PlatformAdministratorOnlyTest).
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

        /** La configuration complete d'un IdP neuf. */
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

    /** {@link #ensure(RealmResource, Endpoints)} sans reparation de la configuration de l'IdP. */
    public static List<String> ensure(RealmResource realm) {
        return ensure(realm, Endpoints.NONE);
    }

    /**
     * Pose ce qui manque. Rend les changements faits ; vide si le realm n'a pas l'IdP {@code admin}.
     * Avec des {@code endpoints} renseignes, remet aussi la configuration OIDC de l'IdP d'aplomb.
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
            role.setDescription("Federe depuis le realm de la plateforme (indice, verifie par le broker)");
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
            changes.add("mappeur " + MAPPER_NAME);
        }
        return changes;
    }

    private static boolean isBlankBase(Endpoints endpoints) {
        return endpoints == null || endpoints.publicBase() == null || endpoints.publicBase().isBlank();
    }
}

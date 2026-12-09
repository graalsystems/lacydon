package graal.systems.tenant.identity.keycloak;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.ClientRepresentation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Le client PUBLIC {@code graal-cli} d'un realm de locataire (lot KG2b, ADR 0114 addendum) : la CLI {@code graal login}
 * obtient par lui, en DEVICE FLOW (RFC 8628) et rien d'autre, un jeton d'utilisateur que graal-api n'accepte comme tel que
 * sur les routes {@code /kerberos/kdc/me/*} ({@code TenantBasedReactiveAuthenticationManagerResolver#isCliPath}).
 *
 * <p>Consentement exigé (écran « graal CLI : obtenir des tickets Kerberos à votre nom »), code d'appareil de 5 min,
 * session de 30 min d'inactivité et 8 h au plus. Ni code d'autorisation (aucune URI de redirection à détourner), ni mot de passe (ROPC), ni implicite, ni compte de
 * service, ni secret. Aucun mappeur d'audience : graal-api ne contrôle pas {@code aud} (émetteur et signature seulement,
 * comme pour {@code graal-ui}) ; il reconnaît le client par {@code azp}.</p>
 *
 * <p>{@link #ensure} est idempotent : le client absent est créé ; présent, ses flux sont remis à ceux-ci s'ils ont dérivé
 * (un flux activé à la main dans la console de Keycloak est refermé) ; rien d'autre n'est touché.</p>
 */
public final class CliClient {

    private CliClient() {
    }

    /** Code d'appareil 5 min ; session de la CLI 30 min d'inactivité, 8 h au plus (la durée d'un TGT). */
    static final Map<String, String> LIMITS = Map.of(
            "oauth2.device.code.lifespan", "300",
            "client.session.idle.timeout", "1800",
            "client.session.max.lifespan", "28800",
            "display.on.consent.screen", "true",
            "consent.screen.text", "graal CLI : obtenir des tickets Kerberos à votre nom (8 h au plus)");

    static final List<String> DEFAULT_SCOPES = List.of("acr", "basic", "email", "profile", "roles", "web-origins");

    public static ClientRepresentation representation(String clientId) {
        ClientRepresentation client = new ClientRepresentation();
        client.setClientId(clientId);
        client.setName("graal CLI");
        client.setDescription("graal login (device flow) : tickets Kerberos des utilisateurs par SSO");
        client.setEnabled(true);
        client.setProtocol("openid-connect");
        client.setNotBefore(0);
        client.setDefaultClientScopes(DEFAULT_SCOPES);
        client.setOptionalClientScopes(List.of());
        client.setRedirectUris(List.of());
        client.setWebOrigins(List.of());
        applyFlows(client);
        return client;
    }

    /** Les seuls réglages que {@link #ensure} impose : public, device flow seul. */
    static void applyFlows(ClientRepresentation client) {
        client.setPublicClient(true);
        client.setBearerOnly(false);
        client.setStandardFlowEnabled(false);
        client.setImplicitFlowEnabled(false);
        client.setDirectAccessGrantsEnabled(false);
        client.setServiceAccountsEnabled(false);
        client.setAuthorizationServicesEnabled(false);
        // Revue sécurité du 2026-11-09 : un lien de vérification hameçonné (verification_uri_complete porte le code) ne
        // s'approuve pas sans un écran qui dit ce qui est donné ; code d'appareil et session courts.
        client.setConsentRequired(true);
        Map<String, String> attributes = new HashMap<>(client.getAttributes() == null ? Map.of() : client.getAttributes());
        attributes.put("oauth2.device.authorization.grant.enabled", "true");
        attributes.put("oidc.ciba.grant.enabled", "false");
        attributes.put("use.refresh.tokens", "true");
        attributes.put("client_credentials.use_refresh_token", "false");
        attributes.putAll(LIMITS);
        client.setAttributes(attributes);
    }

    /** Ce qui s'écarte des flux imposés, nommé (vide : conforme). */
    static List<String> drift(ClientRepresentation client) {
        List<String> drift = new ArrayList<>();
        if (!Boolean.TRUE.equals(client.isPublicClient())) {
            drift.add("publicClient");
        }
        if (!Boolean.TRUE.equals(client.isConsentRequired())) {
            drift.add("consentRequired");
        }
        if (Boolean.TRUE.equals(client.isBearerOnly())) {
            drift.add("bearerOnly");
        }
        if (!Boolean.FALSE.equals(client.isStandardFlowEnabled())) {
            drift.add("standardFlowEnabled");
        }
        if (Boolean.TRUE.equals(client.isImplicitFlowEnabled())) {
            drift.add("implicitFlowEnabled");
        }
        if (Boolean.TRUE.equals(client.isDirectAccessGrantsEnabled())) {
            drift.add("directAccessGrantsEnabled");
        }
        if (Boolean.TRUE.equals(client.isServiceAccountsEnabled())) {
            drift.add("serviceAccountsEnabled");
        }
        if (Boolean.TRUE.equals(client.getAuthorizationServicesEnabled())) {
            drift.add("authorizationServicesEnabled");
        }
        Map<String, String> attributes = client.getAttributes() == null ? Map.of() : client.getAttributes();
        if (!"true".equals(attributes.get("oauth2.device.authorization.grant.enabled"))) {
            drift.add("oauth2.device.authorization.grant.enabled");
        }
        if ("true".equals(attributes.get("oidc.ciba.grant.enabled"))) {
            drift.add("oidc.ciba.grant.enabled");
        }
        LIMITS.forEach((key, value) -> {
            if (!value.equals(attributes.get(key))) {
                drift.add(key);
            }
        });
        return drift;
    }

    /** Crée ou remet d'aplomb {@code clientId} dans {@code realm} ; rend les changements faits. */
    public static List<String> ensure(RealmResource realm, String clientId) {
        Objects.requireNonNull(clientId, "clientId");
        List<ClientRepresentation> found = realm.clients().findByClientId(clientId);
        if (found == null || found.isEmpty()) {
            try (var response = realm.clients().create(representation(clientId))) {
                int status = response.getStatus();
                if (status != 201 && status != 409) {
                    throw new IllegalStateException("création du client " + clientId + " : HTTP " + status);
                }
            }
            return List.of("client " + clientId + " créé (device flow seul)");
        }
        ClientRepresentation existing = found.get(0);
        List<String> drift = drift(existing);
        if (drift.isEmpty()) {
            return List.of();
        }
        applyFlows(existing);
        realm.clients().get(existing.getId()).update(existing);
        return List.of("client " + clientId + " remis au device flow seul (" + String.join(", ", drift) + ")");
    }
}

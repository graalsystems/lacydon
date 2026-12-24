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
 * The PUBLIC client {@code graal-cli} of a tenant realm (lot KG2b, ADR 0114 addendum): through it, the {@code
 * graal login} CLI obtains, by DEVICE FLOW (RFC 8628) and nothing else, a user token that graal-api accepts as
 * such only on the {@code /kerberos/kdc/me/*} routes ({@code
 * TenantBasedReactiveAuthenticationManagerResolver#isCliPath}).
 *
 * <p>Consent required (screen "graal CLI: obtain Kerberos tickets in your name"), device code of 5 min,
 * session of 30 min of inactivity and 8 h at most. Neither authorization code (no redirect URI to hijack), nor
 * password (ROPC), nor implicit, nor service account, nor secret. No audience mapper: graal-api does not check
 * {@code aud} (issuer and signature only, as for {@code graal-ui}); it recognizes the client by {@code azp}.</p>
 *
 * <p>{@link #ensure} is idempotent: an absent client is created; a present one has its flows reset to these if
 * they drifted (a flow enabled by hand in the Keycloak console is closed again); nothing else is touched.</p>
 */
public final class CliClient {

    private CliClient() {
    }

    /** Device code 5 min; CLI session 30 min idle, 8 h at most (the lifetime of a TGT). */
    static final Map<String, String> LIMITS = Map.of(
            "oauth2.device.code.lifespan", "300",
            "client.session.idle.timeout", "1800",
            "client.session.max.lifespan", "28800",
            "display.on.consent.screen", "true",
            "consent.screen.text", "graal CLI: obtain Kerberos tickets in your name (8 h at most)");

    static final List<String> DEFAULT_SCOPES = List.of("acr", "basic", "email", "profile", "roles", "web-origins");

    public static ClientRepresentation representation(String clientId) {
        ClientRepresentation client = new ClientRepresentation();
        client.setClientId(clientId);
        client.setName("graal CLI");
        client.setDescription("graal login (device flow): users' Kerberos tickets through SSO");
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

    /** The only settings that {@link #ensure} imposes: public, device flow only. */
    static void applyFlows(ClientRepresentation client) {
        client.setPublicClient(true);
        client.setBearerOnly(false);
        client.setStandardFlowEnabled(false);
        client.setImplicitFlowEnabled(false);
        client.setDirectAccessGrantsEnabled(false);
        client.setServiceAccountsEnabled(false);
        client.setAuthorizationServicesEnabled(false);
        // Security review of 2026-11-09: a phished verification link (verification_uri_complete carries the code) cannot
        // be approved without a screen that says what is being granted; short-lived device code and session.
        client.setConsentRequired(true);
        Map<String, String> attributes = new HashMap<>(client.getAttributes() == null ? Map.of() : client.getAttributes());
        attributes.put("oauth2.device.authorization.grant.enabled", "true");
        attributes.put("oidc.ciba.grant.enabled", "false");
        attributes.put("use.refresh.tokens", "true");
        attributes.put("client_credentials.use_refresh_token", "false");
        attributes.putAll(LIMITS);
        client.setAttributes(attributes);
    }

    /** What departs from the imposed flows, listed by name (empty: compliant). */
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

    /** Creates {@code clientId} in {@code realm} or puts it back in order; returns the changes made. */
    public static List<String> ensure(RealmResource realm, String clientId) {
        Objects.requireNonNull(clientId, "clientId");
        List<ClientRepresentation> found = realm.clients().findByClientId(clientId);
        if (found == null || found.isEmpty()) {
            try (var response = realm.clients().create(representation(clientId))) {
                int status = response.getStatus();
                if (status != 201 && status != 409) {
                    throw new IllegalStateException("creation of client " + clientId + ": HTTP " + status);
                }
            }
            return List.of("client " + clientId + " created (device flow only)");
        }
        ClientRepresentation existing = found.get(0);
        List<String> drift = drift(existing);
        if (drift.isEmpty()) {
            return List.of();
        }
        applyFlows(existing);
        realm.clients().get(existing.getId()).update(existing);
        return List.of("client " + clientId + " reset to device flow only (" + String.join(", ", drift) + ")");
    }
}

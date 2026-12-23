package graal.systems.iam.keycloak;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.core.Response;
import lombok.extern.slf4j.Slf4j;
import org.keycloak.admin.client.resource.AuthenticationManagementResource;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.AuthenticationExecutionInfoRepresentation;
import org.keycloak.representations.idm.AuthenticatorConfigRepresentation;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * ADR 0128 (2026-12-17): the identity provider to which a tenant's realm AUTOMATICALLY REDIRECTS —
 * the {@code defaultProvider} setting of the "Identity Provider Redirector" execution
 * ({@code identity-provider-redirector}) of the browser flow. The user who typed their organization
 * in the console lands directly on their company's SSO, without seeing the realm's form.
 *
 * <p>An explicit {@code kc_idp_hint} always wins (Keycloak reads it before {@code defaultProvider}):
 * the platform administrator's login ({@code kc_idp_hint=admin}, hidden {@code admin} IdP) stays
 * open. An EMPTY {@code kc_idp_hint} skips the redirect (realm form: emergency access).</p>
 *
 * <p>Set on Keycloak's {@code browser} flow AND on the flow bound to the realm if it is another one (that of
 * graal's
 * two-factor authentication, {@link KeycloakMfaPolicyAdapter}): switching the MFA policy to {@code OFF} goes
 * back to
 * {@code browser}, which already carries it; recreating graal's flow copies it again from {@code browser}. Only
 * first-level executions are touched; nothing is created when the flow has no redirector.</p>
 */
@Slf4j
public final class KeycloakDefaultIdentityProvider {

    static final String REDIRECTOR = "identity-provider-redirector";
    static final String DEFAULT_PROVIDER = "defaultProvider";
    static final String BROWSER = "browser";

    private KeycloakDefaultIdentityProvider() {
    }

    /** Sets ({@code alias}) or removes ({@code null}) the redirect on {@code browser} and on the realm's flow. */
    public static void apply(RealmResource realm, String alias) {
        Set<String> flows = new LinkedHashSet<>();
        flows.add(BROWSER);
        String bound = realm.toRepresentation().getBrowserFlow();
        if (bound != null && !bound.isBlank()) {
            flows.add(bound);
        }
        for (String flow : flows) {
            set(realm.flows(), flow, alias);
        }
    }

    /** The provider to which the flow bound to the realm automatically redirects, empty otherwise. */
    public static Optional<String> read(RealmResource realm) {
        String bound = realm.toRepresentation().getBrowserFlow();
        return configured(realm.flows(), bound == null || bound.isBlank() ? BROWSER : bound);
    }

    /** The {@code defaultProvider} of the first-level redirector of {@code flowAlias}, empty otherwise. */
    static Optional<String> configured(AuthenticationManagementResource flows, String flowAlias) {
        for (AuthenticationExecutionInfoRepresentation execution : redirectors(flows, flowAlias)) {
            String configId = execution.getAuthenticationConfig();
            if (configId == null) {
                continue;
            }
            AuthenticatorConfigRepresentation config = flows.getAuthenticatorConfig(configId);
            String provider = config == null || config.getConfig() == null ? null : config.getConfig().get(DEFAULT_PROVIDER);
            if (provider != null && !provider.isBlank()) {
                return Optional.of(provider);
            }
        }
        return Optional.empty();
    }

    /** Sets ({@code alias}) or removes ({@code null}) {@code defaultProvider} on {@code flowAlias}. Idempotent. */
    static void set(AuthenticationManagementResource flows, String flowAlias, String alias) {
        List<AuthenticationExecutionInfoRepresentation> redirectors = redirectors(flows, flowAlias);
        if (redirectors.isEmpty()) {
            log.warn("flow {}: no first-level 'Identity Provider Redirector' — automatic redirect not set", flowAlias);
            return;
        }
        for (AuthenticationExecutionInfoRepresentation execution : redirectors) {
            String configId = execution.getAuthenticationConfig();
            if (alias == null) {
                if (configId != null) {
                    AuthenticatorConfigRepresentation config = flows.getAuthenticatorConfig(configId);
                    Map<String, String> values = new HashMap<>(config.getConfig() == null ? Map.of() : config.getConfig());
                    if (values.remove(DEFAULT_PROVIDER) != null) {
                        if (values.isEmpty()) {
                            flows.removeAuthenticatorConfig(configId);
                        } else {
                            config.setConfig(values);
                            flows.updateAuthenticatorConfig(configId, config);
                        }
                    }
                }
                continue;
            }
            if (configId != null) {
                AuthenticatorConfigRepresentation config = flows.getAuthenticatorConfig(configId);
                Map<String, String> values = new HashMap<>(config.getConfig() == null ? Map.of() : config.getConfig());
                if (!alias.equals(values.put(DEFAULT_PROVIDER, alias))) {
                    config.setConfig(values);
                    flows.updateAuthenticatorConfig(configId, config);
                }
                continue;
            }
            AuthenticatorConfigRepresentation config = new AuthenticatorConfigRepresentation();
            config.setAlias("graal-default-idp-" + flowAlias.replaceAll("[^A-Za-z0-9-]", "-"));
            config.setConfig(Map.of(DEFAULT_PROVIDER, alias));
            try (Response created = flows.newExecutionConfig(execution.getId(), config)) {
                if (created.getStatus() / 100 != 2) {
                    throw new IllegalStateException("configuration of the redirector of flow " + flowAlias + " refused: " + created.getStatus());
                }
            }
        }
    }

    private static List<AuthenticationExecutionInfoRepresentation> redirectors(AuthenticationManagementResource flows, String flowAlias) {
        try {
            List<AuthenticationExecutionInfoRepresentation> executions = flows.getExecutions(flowAlias);
            return executions == null ? List.of() : executions.stream()
                    .filter(e -> REDIRECTOR.equals(e.getProviderId()) && e.getLevel() == 0)
                    .toList();
        } catch (NotFoundException e) {
            return List.of();
        }
    }
}

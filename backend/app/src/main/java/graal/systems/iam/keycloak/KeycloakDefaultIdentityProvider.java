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
 * ADR 0128 (2026-12-17) : le fournisseur d'identité vers lequel le realm d'un locataire RENVOIE D'OFFICE —
 * le réglage {@code defaultProvider} de l'exécution « Identity Provider Redirector »
 * ({@code identity-provider-redirector}) du flux de navigateur. L'utilisateur qui a saisi son organisation
 * dans la console arrive directement sur le SSO de son entreprise, sans voir le formulaire du realm.
 *
 * <p>Un {@code kc_idp_hint} explicite l'emporte toujours (Keycloak le lit avant {@code defaultProvider}) :
 * la connexion de l'administrateur de la plateforme ({@code kc_idp_hint=admin}, IdP caché {@code admin}) reste
 * ouverte. Un {@code kc_idp_hint} VIDE fait sauter le renvoi (formulaire du realm : accès de secours).</p>
 *
 * <p>Posé sur le flux {@code browser} de Keycloak ET sur le flux lié au realm s'il est autre (celui du double
 * facteur de graal, {@link KeycloakMfaPolicyAdapter}) : passer la politique MFA à {@code OFF} rebascule sur
 * {@code browser}, qui le porte déjà ; la recréation du flux de graal le recopie depuis {@code browser}. Seules
 * les exécutions de premier niveau sont touchées ; rien n'est créé quand le flux n'a pas de redirecteur.</p>
 */
@Slf4j
public final class KeycloakDefaultIdentityProvider {

    static final String REDIRECTOR = "identity-provider-redirector";
    static final String DEFAULT_PROVIDER = "defaultProvider";
    static final String BROWSER = "browser";

    private KeycloakDefaultIdentityProvider() {
    }

    /** Pose ({@code alias}) ou retire ({@code null}) le renvoi d'office sur {@code browser} et sur le flux lié au realm. */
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

    /** Le fournisseur vers lequel le flux lié au realm renvoie d'office, vide sinon. */
    public static Optional<String> read(RealmResource realm) {
        String bound = realm.toRepresentation().getBrowserFlow();
        return configured(realm.flows(), bound == null || bound.isBlank() ? BROWSER : bound);
    }

    /** Le {@code defaultProvider} du redirecteur de premier niveau de {@code flowAlias}, vide sinon. */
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

    /** Pose ({@code alias}) ou retire ({@code null}) le {@code defaultProvider} des redirecteurs de {@code flowAlias}. Idempotent. */
    static void set(AuthenticationManagementResource flows, String flowAlias, String alias) {
        List<AuthenticationExecutionInfoRepresentation> redirectors = redirectors(flows, flowAlias);
        if (redirectors.isEmpty()) {
            log.warn("flux {} : aucun « Identity Provider Redirector » de premier niveau — renvoi d'office non posé", flowAlias);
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
                    throw new IllegalStateException("configuration du redirecteur du flux " + flowAlias + " refusée : " + created.getStatus());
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

package graal.systems.iam.keycloak;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.iam.IdentityProviderTypes;
import jakarta.ws.rs.core.Response;
import lombok.extern.slf4j.Slf4j;
import org.keycloak.admin.client.resource.AuthenticationManagementResource;
import org.keycloak.admin.client.resource.IdentityProviderResource;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.AuthenticationExecutionInfoRepresentation;
import org.keycloak.representations.idm.AuthenticationFlowRepresentation;
import org.keycloak.representations.idm.IdentityProviderMapperRepresentation;
import org.keycloak.representations.idm.IdentityProviderRepresentation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * ADR 0129 (2026-12-17): the AUTOMATIC LINKING, by email address, of the existing accounts of a
 * tenant realm on the first sign-in through an identity provider DECLARED BY THE OPERATOR
 * ({@code api.declaredIdentityProviders}, {@code linkExistingAccountsByEmail: true}).
 *
 * <p>Without it, a local account that already has the address of an SSO user sees, on their first login through
 * that
 * SSO, Keycloak's "this account already exists, link it?" step ({@code first broker login} flow, address not
 * considered verified). With it:</p>
 * <ul>
 *   <li>the provider carries {@code trustEmail: true} (the SSO address is considered verified) and
 *       {@code firstBrokerLoginFlowAlias} = {@value #FLOW};</li>
 *   <li>{@value #FLOW}: {@code idp-create-user-if-unique} (ALTERNATIVE — no account with the same address:
 *   creation;
 *       otherwise it notes the existing account and hands over) THEN {@code idp-auto-link} (ALTERNATIVE — that
 *       account
 *       is linked WITHOUT a profile review, without a form, without a confirmation email). This is the recipe of
 *       the
 *       Keycloak documentation. {@code idp-detect-existing-broker-user} does NOT belong there: behind
 *       {@code idp-create-user-if-unique}, it finds the account already noted, returns "attempted", and an
 *       attempted
 *       REQUIRED execution makes the login fail ("Invalid username or password", measured on Keycloak
 *       26.7.4);</li>
 *   <li>a {@value #USERNAME_MAPPER} mapper ({@code oidc-username-idp-mapper}, {@code ${CLAIM.email}}): the
 *   imported
 *       user name IS the address. Keycloak looks up the existing account by address THEN by user
 *       name; without this mapper, a {@code preferred_username} of the SSO equal to the name of a local account
 *       with
 *       ANOTHER address would link it. With it, both lookups are on the address.</li>
 * </ul>
 *
 * <p><strong>This is safe ONLY because the provider is declared in git by the operator</strong> (human review
 * and
 * merge of the chart) <strong>and its addresses are verified upstream</strong> (Diametral's SSO, backed by
 * Entra). On an arbitrary provider, it is an account takeover: whoever controls an address at the IdP — or an
 * IdP
 * that verifies none — enters the local account with the same address, tenant administrator included. Hence:
 * none of this is reachable through the public API ({@code POST/PATCH /api/v1/identity-providers}) —
 * {@link KeycloakFederation#identityProvider} always sets {@code trustEmail: false} and
 * {@code first broker login}, no {@code metadata} key asks for it, and the domain's inbound port does not expose
 * this convergence. A PATCH through the API of a declared provider therefore removes the linking until the next
 * round
 * of the reconciliation (the safe direction).</p>
 *
 * <p>Convergence: a realm provider that carries {@value #FLOW} without being in the declared set (entry removed
 * or switched to {@code false}) goes back to {@code first broker login} and {@code trustEmail: false}. Nothing
 * else is
 * touched, nothing is deleted (neither provider, nor flow, nor mapper). Nothing is written when the realm
 * conforms.</p>
 */
@Slf4j
public final class KeycloakTrustedBrokerLogin {

    public static final String FLOW = "graal-trusted-broker-login";
    static final String DEFAULT_FLOW = "first broker login";
    static final String CREATE_IF_UNIQUE = "idp-create-user-if-unique";
    static final String AUTO_LINK = "idp-auto-link";
    static final String USERNAME_MAPPER = "graal-username-from-email";
    static final String USERNAME_MAPPER_TYPE = "oidc-username-idp-mapper";
    static final Map<String, String> USERNAME_MAPPER_CONFIG = Map.of("template", "${CLAIM.email}", "syncMode", "INHERIT", "target", "LOCAL");
    static final String ALTERNATIVE = "ALTERNATIVE";

    private KeycloakTrustedBrokerLogin() {
    }

    /**
     * A round on the realm: the {@code linked} providers (alias = graal id) link existing accounts by
     * address; if {@code revokeOthers}, any OTHER provider that carries {@value #FLOW} is returned to the default
     * flow.
     * Returns the changes made (empty: nothing written).
     */
    static List<String> converge(RealmResource realm, Set<String> linked, boolean revokeOthers) {
        List<String> changes = new ArrayList<>();
        List<IdentityProviderRepresentation> providers = realm.identityProviders().findAll();
        boolean flowChecked = false;
        for (String alias : linked) {
            Optional<IdentityProviderRepresentation> found = providers.stream().filter(p -> alias.equals(p.getAlias())).findFirst();
            if (found.isEmpty()) {
                log.warn("identity provider {} missing from realm {}: address-based linking not set", alias, realm.toRepresentation().getRealm());
                continue;
            }
            if (!flowChecked) {
                changes.addAll(ensureFlow(realm.flows()));
                flowChecked = true;
            }
            IdentityProviderRepresentation idp = found.get();
            IdentityProviderResource resource = realm.identityProviders().get(alias);
            if (!FLOW.equals(idp.getFirstBrokerLoginFlowAlias()) || !Boolean.TRUE.equals(idp.isTrustEmail())) {
                IdentityProviderRepresentation full = resource.toRepresentation();
                full.setTrustEmail(true);
                full.setFirstBrokerLoginFlowAlias(FLOW);
                resource.update(full);
                changes.add("provider " + alias + ": trustEmail, first broker login through " + FLOW);
            }
            if (IdentityProviderTypes.isOidc(idp.getProviderId())) {
                ensureUsernameMapper(resource, alias).ifPresent(changes::add);
            }
        }
        if (revokeOthers) {
            for (IdentityProviderRepresentation idp : providers) {
                if (linked.contains(idp.getAlias()) || !FLOW.equals(idp.getFirstBrokerLoginFlowAlias())) {
                    continue;
                }
                IdentityProviderResource resource = realm.identityProviders().get(idp.getAlias());
                IdentityProviderRepresentation full = resource.toRepresentation();
                full.setTrustEmail(false);
                full.setFirstBrokerLoginFlowAlias(DEFAULT_FLOW);
                resource.update(full);
                changes.add("provider " + idp.getAlias() + ": address-based linking REMOVED (not declared), " + DEFAULT_FLOW);
            }
        }
        return changes;
    }

    /** Creates {@value #FLOW} if missing, completes its executions and their requirements. Returns the changes made. */
    static List<String> ensureFlow(AuthenticationManagementResource flows) {
        List<String> changes = new ArrayList<>();
        boolean exists = flows.getFlows().stream().anyMatch(f -> FLOW.equals(f.getAlias()));
        if (!exists) {
            AuthenticationFlowRepresentation top = new AuthenticationFlowRepresentation();
            top.setAlias(FLOW);
            top.setDescription("graal (ADR 0129): first login through a provider DECLARED BY THE OPERATOR — creation, "
                    + "or automatic linking of the existing account with the same address");
            top.setProviderId("basic-flow");
            top.setTopLevel(true);
            top.setBuiltIn(false);
            try (Response created = flows.createFlow(top)) {
                if (created.getStatus() / 100 != 2) {
                    throw new IllegalStateException("flow " + FLOW + " not created: " + created.getStatus());
                }
            }
            changes.add("flow " + FLOW + " created");
        }
        List<AuthenticationExecutionInfoRepresentation> executions = executions(flows, FLOW);
        boolean added = false;
        // In order: creation if unique BEFORE linking (which reads the existing account that the former noted).
        for (String provider : List.of(CREATE_IF_UNIQUE, AUTO_LINK)) {
            if (executions.stream().noneMatch(e -> e.getLevel() == 0 && provider.equals(e.getProviderId()))) {
                flows.addExecution(FLOW, Map.of("provider", provider));
                added = true;
            }
        }
        if (added) {
            executions = executions(flows, FLOW);
            if (exists) {
                changes.add("flow " + FLOW + ": executions completed");
            }
        }
        // An added execution is born DISABLED: the requirements are set (or restored) here.
        for (AuthenticationExecutionInfoRepresentation execution : executions) {
            boolean ours = execution.getLevel() == 0
                    && (CREATE_IF_UNIQUE.equals(execution.getProviderId()) || AUTO_LINK.equals(execution.getProviderId()));
            if (ours && !ALTERNATIVE.equals(execution.getRequirement())) {
                execution.setRequirement(ALTERNATIVE);
                flows.updateExecutions(FLOW, execution);
                if (exists && !added) {
                    changes.add("flow " + FLOW + ": " + label(execution) + " → " + ALTERNATIVE);
                }
            }
        }
        return changes;
    }

    private static String label(AuthenticationExecutionInfoRepresentation execution) {
        return execution.getProviderId() != null ? execution.getProviderId() : execution.getDisplayName();
    }

    private static List<AuthenticationExecutionInfoRepresentation> executions(AuthenticationManagementResource flows, String alias) {
        try {
            List<AuthenticationExecutionInfoRepresentation> executions = flows.getExecutions(alias);
            return executions == null ? List.of() : executions;
        } catch (jakarta.ws.rs.NotFoundException e) {
            return List.of();
        }
    }

    /** The imported user name = the address (see the class). Returns the change made, empty if it conforms. */
    private static Optional<String> ensureUsernameMapper(IdentityProviderResource resource, String alias) {
        List<IdentityProviderMapperRepresentation> mappers = resource.getMappers();
        Optional<IdentityProviderMapperRepresentation> existing = mappers == null ? Optional.empty()
                : mappers.stream().filter(m -> USERNAME_MAPPER.equals(m.getName())).findFirst();
        if (existing.isEmpty()) {
            IdentityProviderMapperRepresentation mapper = new IdentityProviderMapperRepresentation();
            mapper.setName(USERNAME_MAPPER);
            mapper.setIdentityProviderAlias(alias);
            mapper.setIdentityProviderMapper(USERNAME_MAPPER_TYPE);
            mapper.setConfig(new HashMap<>(USERNAME_MAPPER_CONFIG));
            try (Response created = resource.addMapper(mapper)) {
                if (created.getStatus() / 100 != 2) {
                    throw new IllegalStateException("mapper " + USERNAME_MAPPER + " not created: " + created.getStatus());
                }
            }
            return Optional.of("provider " + alias + ": mapper " + USERNAME_MAPPER + " created");
        }
        IdentityProviderMapperRepresentation mapper = existing.get();
        Map<String, String> config = new HashMap<>(mapper.getConfig() == null ? Map.of() : mapper.getConfig());
        boolean conform = USERNAME_MAPPER_TYPE.equals(mapper.getIdentityProviderMapper())
                && USERNAME_MAPPER_CONFIG.entrySet().stream().allMatch(e -> Objects.equals(e.getValue(), config.get(e.getKey())));
        if (conform) {
            return Optional.empty();
        }
        config.putAll(USERNAME_MAPPER_CONFIG);
        mapper.setIdentityProviderMapper(USERNAME_MAPPER_TYPE);
        mapper.setConfig(config);
        resource.update(mapper.getId(), mapper);
        return Optional.of("provider " + alias + ": mapper " + USERNAME_MAPPER + " restored");
    }
}

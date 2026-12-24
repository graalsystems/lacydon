package graal.systems.iam.keycloak;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.iam.MfaPolicy;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.adapter.RemoteMfaPolicyAdapter;
import jakarta.ws.rs.core.Response;
import lombok.extern.slf4j.Slf4j;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.AuthenticationManagementResource;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.AuthenticationExecutionInfoRepresentation;
import org.keycloak.representations.idm.AuthenticationFlowRepresentation;
import org.keycloak.representations.idm.AuthenticatorConfigRepresentation;
import org.keycloak.representations.idm.RealmRepresentation;
import org.keycloak.representations.idm.RequiredActionProviderRepresentation;
import org.keycloak.representations.idm.RoleRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * F8.8 (2026-10-11): a tenant's two-factor authentication, in THEIR Keycloak realm.
 *
 * <p>graal sets up a dedicated browser flow, {@value #FLOW}, and binds it to the realm:</p>
 * <pre>
 * graal browser mfa (basic-flow)
 *   auth-cookie                         ALTERNATIVE
 *   identity-provider-redirector        ALTERNATIVE
 *   graal mfa forms                     ALTERNATIVE
 *     auth-username-password-form       REQUIRED
 *     graal mfa second factor           CONDITIONAL (ADMINS) | REQUIRED (ALL)
 *       conditional-user-role           REQUIRED   (ADMINS: realm role graal-mfa-required)
 *       auth-otp-form | webauthn-authenticator   REQUIRED
 * </pre>
 * <p>An account without a configured factor is offered to configure it at login (required actions
 * {@code CONFIGURE_TOTP} / {@code webauthn-register}, enabled here). {@code ADMINS}: graal
 * maintains the realm role {@value #ROLE} on the accounts of its Tenant Administrators (added to the
 * new ones, removed from the others). {@code OFF}: the realm goes back to Keycloak's {@code browser} flow and
 * graal's flow is deleted, and the configurations requested but never done are no longer required
 * ; an already configured factor is still asked for by Keycloak's {@code browser} flow (conditional
 * OTP) — graal never deletes a credential. The policy is READ BACK from the realm:
 * no copy in the database.</p>
 *
 * <p>The automatic redirect to an identity provider ({@link KeycloakDefaultIdentityProvider}, ADR 0128) is
 * copied from the {@code browser} flow into graal's on each recreation.</p>
 *
 * <p>Accepted limitation: the "direct grant" flow ({@code password} grant) is not changed — it is
 * turned off in production ({@code directAccessGrantsEnabled} false on the tenants' clients); service
 * accounts ({@code client_credentials}) go through no browser flow.</p>
 */
@Slf4j
@Service
public class KeycloakMfaPolicyAdapter implements RemoteMfaPolicyAdapter {

    static final String FLOW = "graal browser mfa";
    static final String FORMS = "graal mfa forms";
    static final String SECOND = "graal mfa second factor";
    static final String ROLE = "graal-mfa-required";
    static final String DEFAULT_BROWSER = "browser";
    static final String OTP_FORM = "auth-otp-form";
    static final String WEBAUTHN_FORM = "webauthn-authenticator";
    static final String ROLE_CONDITION = "conditional-user-role";
    static final String CONFIGURE_TOTP = "CONFIGURE_TOTP";
    static final String WEBAUTHN_REGISTER = "webauthn-register";

    private final Keycloak keycloak;

    public KeycloakMfaPolicyAdapter(Keycloak keycloakAdminClient) {
        this.keycloak = keycloakAdminClient;
    }

    @Override
    public Mono<MfaPolicy> findPolicy(Tenant tenant) {
        return Mono.fromCallable(() -> read(this.keycloak.realms().realm(tenant.getRealm())))
                .subscribeOn(Schedulers.boundedElastic());
    }

    static MfaPolicy read(RealmResource realm) {
        RealmRepresentation representation = realm.toRepresentation();
        if (!FLOW.equals(representation.getBrowserFlow())) {
            return MfaPolicy.off();
        }
        List<AuthenticationExecutionInfoRepresentation> executions = realm.flows().getExecutions(FLOW);
        boolean admins = executions.stream().anyMatch(e -> ROLE_CONDITION.equals(e.getProviderId()));
        boolean webauthn = executions.stream().anyMatch(e -> WEBAUTHN_FORM.equals(e.getProviderId()));
        Integer administrators = null;
        if (admins) {
            administrators = realm.roles().get(ROLE).getUserMembers(0, 10_000).size();
        }
        return new MfaPolicy(admins ? MfaPolicy.ADMINS : MfaPolicy.ALL, webauthn ? MfaPolicy.WEBAUTHN : MfaPolicy.OTP, administrators);
    }

    @Override
    public Mono<Void> applyPolicy(Tenant tenant, MfaPolicy policy, List<String> administrators) {
        return Mono.fromRunnable(() -> {
                    RealmResource realm = this.keycloak.realms().realm(tenant.getRealm());
                    try {
                        apply(realm, policy, administrators);
                    } catch (RuntimeException e) {
                        log.error("MFA policy {} not applied to the realm of tenant {} ({})", policy.policy(), tenant.getId(),
                                e.getClass().getSimpleName());
                        throw StandardErrorCodes.MFA_POLICY_UPDATE_FAILED.wrapAsException(e.getClass().getSimpleName());
                    }
                })
                .subscribeOn(Schedulers.boundedElastic())
                .then();
    }

    static void apply(RealmResource realm, MfaPolicy policy, List<String> administrators) {
        AuthenticationManagementResource flows = realm.flows();
        // 1. The realm goes back to Keycloak's flow first: a bound flow cannot be deleted.
        bind(realm, DEFAULT_BROWSER);
        flows.getFlows().stream().filter(f -> FLOW.equals(f.getAlias())).findFirst()
                .ifPresent(existing -> flows.deleteFlow(existing.getId()));
        if (MfaPolicy.OFF.equals(policy.policy())) {
            syncRole(realm, List.of(), false);
            clearPendingActions(realm, Set.of(CONFIGURE_TOTP, WEBAUTHN_REGISTER));
            return;
        }
        boolean admins = MfaPolicy.ADMINS.equals(policy.policy());
        boolean webauthn = MfaPolicy.WEBAUTHN.equals(policy.method());
        // A configuration requested by the previous policy and never done is no longer due.
        clearPendingActions(realm, Set.of(webauthn ? CONFIGURE_TOTP : WEBAUTHN_REGISTER));
        enableRequiredAction(flows, webauthn ? WEBAUTHN_REGISTER : CONFIGURE_TOTP);

        // 2. graal's flow.
        AuthenticationFlowRepresentation top = new AuthenticationFlowRepresentation();
        top.setAlias(FLOW);
        top.setDescription("graal (F8.8): sign-in with two-factor authentication " + policy.policy() + " / " + policy.method());
        top.setProviderId("basic-flow");
        top.setTopLevel(true);
        top.setBuiltIn(false);
        try (Response created = flows.createFlow(top)) {
            if (created.getStatus() / 100 != 2) {
                throw new IllegalStateException("flow not created: " + created.getStatus());
            }
        }
        flows.addExecution(FLOW, Map.of("provider", "auth-cookie"));
        flows.addExecution(FLOW, Map.of("provider", "identity-provider-redirector"));
        flows.addExecutionFlow(FLOW, Map.of("alias", FORMS, "type", "basic-flow", "provider", "registration-page-form",
                "description", "username, password, second factor"));
        flows.addExecution(FORMS, Map.of("provider", "auth-username-password-form"));
        flows.addExecutionFlow(FORMS, Map.of("alias", SECOND, "type", "basic-flow", "provider", "registration-page-form",
                "description", "two-factor"));
        if (admins) {
            flows.addExecution(SECOND, Map.of("provider", ROLE_CONDITION));
        }
        flows.addExecution(SECOND, Map.of("provider", webauthn ? WEBAUTHN_FORM : OTP_FORM));

        // 3. The requirements (an added execution is born DISABLED).
        for (AuthenticationExecutionInfoRepresentation execution : flows.getExecutions(FLOW)) {
            String requirement = requirement(execution, admins);
            if (requirement != null && !requirement.equals(execution.getRequirement())) {
                execution.setRequirement(requirement);
                flows.updateExecutions(FLOW, execution);
            }
            if (admins && ROLE_CONDITION.equals(execution.getProviderId())) {
                AuthenticatorConfigRepresentation config = new AuthenticatorConfigRepresentation();
                config.setAlias("graal-mfa-role-" + Integer.toHexString(System.identityHashCode(execution)));
                config.setConfig(Map.of("condUserRole", ROLE, "negate", "false"));
                try (Response ignored = flows.newExecutionConfig(execution.getId(), config)) {
                    // the response carries nothing useful
                }
            }
        }

        // 3 bis. ADR 0128: the automatic redirect to an identity provider, carried by Keycloak's `browser`
        // flow, follows into graal's flow (recreated on each policy change).
        KeycloakDefaultIdentityProvider.configured(flows, DEFAULT_BROWSER)
                .ifPresent(provider -> KeycloakDefaultIdentityProvider.set(flows, FLOW, provider));

        // 4. The accounts subject to it (ADMINS), then the bound flow.
        syncRole(realm, administrators == null ? List.of() : administrators, admins);
        bind(realm, FLOW);
    }

    static String requirement(AuthenticationExecutionInfoRepresentation execution, boolean admins) {
        String provider = execution.getProviderId();
        String name = execution.getDisplayName();
        if ("auth-cookie".equals(provider) || "identity-provider-redirector".equals(provider) || FORMS.equals(name)) {
            return "ALTERNATIVE";
        }
        if (SECOND.equals(name)) {
            return admins ? "CONDITIONAL" : "REQUIRED";
        }
        if ("auth-username-password-form".equals(provider) || ROLE_CONDITION.equals(provider)
                || OTP_FORM.equals(provider) || WEBAUTHN_FORM.equals(provider)) {
            return "REQUIRED";
        }
        return null;
    }

    static void bind(RealmResource realm, String flow) {
        RealmRepresentation partial = new RealmRepresentation();
        partial.setBrowserFlow(flow);
        realm.update(partial);
    }

    static void enableRequiredAction(AuthenticationManagementResource flows, String alias) {
        RequiredActionProviderRepresentation action = flows.getRequiredAction(alias);
        if (!action.isEnabled()) {
            action.setEnabled(true);
            flows.updateRequiredAction(alias, action);
        }
    }

    /**
     * Removes from the realm accounts the {@code aliases} required actions still pending: Keycloak sets
     * {@code CONFIGURE_TOTP} on an account as soon as the OTP form meets it without a factor, and leaves it
     * there. A lifted policy must not keep requiring it. An ALREADY configured factor stays: Keycloak's
     * {@code browser} flow still asks for it (conditional OTP), graal never deletes
     * a credential.
     */
    static void clearPendingActions(RealmResource realm, Set<String> aliases) {
        int first = 0;
        final int page = 100;
        while (true) {
            List<UserRepresentation> users = realm.users().search(null, first, page, false);
            for (UserRepresentation user : users) {
                List<String> pending = user.getRequiredActions();
                if (pending != null && pending.stream().anyMatch(aliases::contains)) {
                    UserRepresentation partial = new UserRepresentation();
                    partial.setRequiredActions(pending.stream().filter(a -> !aliases.contains(a)).toList());
                    realm.users().get(user.getId()).update(partial);
                }
            }
            if (users.size() < page) {
                return;
            }
            first += page;
        }
    }

    /** The role {@value #ROLE} held by EXACTLY {@code accounts} (empty and irrelevant outside ADMINS). */
    static void syncRole(RealmResource realm, List<String> accounts, boolean create) {
        Optional<RoleRepresentation> role = realm.roles().list().stream().filter(r -> ROLE.equals(r.getName())).findFirst();
        if (role.isEmpty()) {
            if (!create) {
                return;
            }
            RoleRepresentation representation = new RoleRepresentation();
            representation.setName(ROLE);
            representation.setDescription("graal (F8.8): two-factor authentication required — maintained by graal, do not assign by hand");
            realm.roles().create(representation);
            role = Optional.of(realm.roles().get(ROLE).toRepresentation());
        }
        RoleRepresentation representation = role.get();
        Set<String> wanted = new HashSet<>(accounts);
        Set<String> current = new HashSet<>();
        for (UserRepresentation member : realm.roles().get(ROLE).getUserMembers(0, 10_000)) {
            current.add(member.getId());
            if (!wanted.contains(member.getId())) {
                realm.users().get(member.getId()).roles().realmLevel().remove(List.of(representation));
            }
        }
        for (String account : wanted) {
            if (!current.contains(account)) {
                try {
                    realm.users().get(account).roles().realmLevel().add(List.of(representation));
                } catch (jakarta.ws.rs.NotFoundException e) {
                    log.warn("Account {} missing from the realm: not subject to two-factor authentication", account);
                }
            }
        }
    }
}

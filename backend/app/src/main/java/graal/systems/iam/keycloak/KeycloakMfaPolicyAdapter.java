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
 * F8.8 (2026-10-11) : le double facteur d'un locataire, dans SON realm Keycloak.
 *
 * <p>graal pose un flux de navigateur dedie, {@value #FLOW}, et le lie au realm :</p>
 * <pre>
 * graal browser mfa (basic-flow)
 *   auth-cookie                         ALTERNATIVE
 *   identity-provider-redirector        ALTERNATIVE
 *   graal mfa forms                     ALTERNATIVE
 *     auth-username-password-form       REQUIRED
 *     graal mfa second factor           CONDITIONAL (ADMINS) | REQUIRED (ALL)
 *       conditional-user-role           REQUIRED   (ADMINS : role de realm graal-mfa-required)
 *       auth-otp-form | webauthn-authenticator   REQUIRED
 * </pre>
 * <p>Un compte sans facteur configure se voit proposer de le configurer a la connexion (actions
 * requises {@code CONFIGURE_TOTP} / {@code webauthn-register}, activees ici). {@code ADMINS} : graal
 * tient le role de realm {@value #ROLE} sur les comptes de ses Tenant Administrators (ajoute aux
 * nouveaux, retire aux autres). {@code OFF} : le realm revient au flux {@code browser} de Keycloak et le
 * flux de graal est supprime, et les configurations demandees mais jamais faites ne sont plus exigees
 * ; un facteur deja configure reste demande par le flux {@code browser} de Keycloak (OTP
 * conditionnel) — graal ne supprime jamais une credential. La politique se RELIT dans le realm :
 * aucune copie en base.</p>
 *
 * <p>Le renvoi d'office vers un fournisseur d'identite ({@link KeycloakDefaultIdentityProvider}, ADR 0128) est
 * recopie du flux {@code browser} dans celui de graal a chaque recreation.</p>
 *
 * <p>Limite assumee : le flux « direct grant » (grant {@code password}) n'est pas modifie — il est
 * coupe en production ({@code directAccessGrantsEnabled} faux sur les clients des locataires) ; les
 * comptes de service ({@code client_credentials}) ne passent par aucun flux de navigateur.</p>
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
                        log.error("Politique MFA {} non appliquee au realm du locataire {} ({})", policy.policy(), tenant.getId(),
                                e.getClass().getSimpleName());
                        throw StandardErrorCodes.MFA_POLICY_UPDATE_FAILED.wrapAsException(e.getClass().getSimpleName());
                    }
                })
                .subscribeOn(Schedulers.boundedElastic())
                .then();
    }

    static void apply(RealmResource realm, MfaPolicy policy, List<String> administrators) {
        AuthenticationManagementResource flows = realm.flows();
        // 1. Le realm revient d'abord au flux de Keycloak : un flux lie ne se supprime pas.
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
        // Une configuration demandee par la politique precedente et jamais faite n'est plus due.
        clearPendingActions(realm, Set.of(webauthn ? CONFIGURE_TOTP : WEBAUTHN_REGISTER));
        enableRequiredAction(flows, webauthn ? WEBAUTHN_REGISTER : CONFIGURE_TOTP);

        // 2. Le flux de graal.
        AuthenticationFlowRepresentation top = new AuthenticationFlowRepresentation();
        top.setAlias(FLOW);
        top.setDescription("graal (F8.8) : connexion avec double facteur " + policy.policy() + " / " + policy.method());
        top.setProviderId("basic-flow");
        top.setTopLevel(true);
        top.setBuiltIn(false);
        try (Response created = flows.createFlow(top)) {
            if (created.getStatus() / 100 != 2) {
                throw new IllegalStateException("flux non cree : " + created.getStatus());
            }
        }
        flows.addExecution(FLOW, Map.of("provider", "auth-cookie"));
        flows.addExecution(FLOW, Map.of("provider", "identity-provider-redirector"));
        flows.addExecutionFlow(FLOW, Map.of("alias", FORMS, "type", "basic-flow", "provider", "registration-page-form",
                "description", "identifiant, mot de passe, double facteur"));
        flows.addExecution(FORMS, Map.of("provider", "auth-username-password-form"));
        flows.addExecutionFlow(FORMS, Map.of("alias", SECOND, "type", "basic-flow", "provider", "registration-page-form",
                "description", "double facteur"));
        if (admins) {
            flows.addExecution(SECOND, Map.of("provider", ROLE_CONDITION));
        }
        flows.addExecution(SECOND, Map.of("provider", webauthn ? WEBAUTHN_FORM : OTP_FORM));

        // 3. Les exigences (une execution ajoutee nait DISABLED).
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
                    // la reponse ne porte rien d'utile
                }
            }
        }

        // 3 bis. ADR 0128 : le renvoi d'office vers un fournisseur d'identite, porte par le flux `browser` de
        // Keycloak, suit dans le flux de graal (recree a chaque changement de politique).
        KeycloakDefaultIdentityProvider.configured(flows, DEFAULT_BROWSER)
                .ifPresent(provider -> KeycloakDefaultIdentityProvider.set(flows, FLOW, provider));

        // 4. Les comptes soumis (ADMINS), puis le flux lie.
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
     * Retire des comptes du realm les actions requises {@code aliases} encore en attente : Keycloak pose
     * {@code CONFIGURE_TOTP} sur un compte des que le formulaire OTP le rencontre sans facteur, et l'y
     * laisse. Une politique levee ne doit pas continuer a l'exiger. Un facteur DEJA configure reste : le
     * flux {@code browser} de Keycloak le demande encore (OTP conditionnel), graal ne supprime jamais
     * une credential.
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

    /** Le role {@value #ROLE} porte EXACTEMENT par {@code accounts} (vide et sans objet hors ADMINS). */
    static void syncRole(RealmResource realm, List<String> accounts, boolean create) {
        Optional<RoleRepresentation> role = realm.roles().list().stream().filter(r -> ROLE.equals(r.getName())).findFirst();
        if (role.isEmpty()) {
            if (!create) {
                return;
            }
            RoleRepresentation representation = new RoleRepresentation();
            representation.setName(ROLE);
            representation.setDescription("graal (F8.8) : double facteur obligatoire — tenu par graal, ne pas affecter a la main");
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
                    log.warn("Compte {} absent du realm : non soumis au double facteur", account);
                }
            }
        }
    }
}

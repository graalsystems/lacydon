package graal.systems.tenant.identity.keycloak;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.userprofile.config.UPAttribute;
import org.keycloak.representations.userprofile.config.UPAttributePermissions;
import org.keycloak.representations.userprofile.config.UPConfig;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The NAME of an account in a tenant realm is never chosen by the person themselves (second review of DK1,
 * 2026-12-07, ADR 0125). The name of a user's Kerberos principal is that of their Keycloak account
 * ({@code ManagedKdcManager}, KG2b and DK1), and {@code auth_to_local} DEFAULT turns it into a LOCAL Hadoop
 * account: a name chosen in place of someone else's would open that other person's files.
 *
 * <p>However, Keycloak 26 lets the person edit their name at the FIRST pass through one of the tenant's
 * identity providers ("Review Profile" of the {@code first broker login} flow, context {@code IDP_REVIEW}:
 * {@code editUsernameCondition} only looks at {@code registrationEmailAsUsername}, not {@code
 * editUsernameAllowed}) — measured by {@code
 * KeycloakFederationLiveTest#theUsernameIsNotChosenAtTheFirstBrokerLogin}. The realm setting {@code
 * editUsernameAllowed} (false by default) only covers the account console.</p>
 *
 * <p>Fix: the permission to EDIT the {@code username} attribute of the declarative user profile is reserved to
 * {@code admin} (the admin API, that of graal-api and SCIM, which CREATES accounts under the name it chooses;
 * renaming was already refused there, {@code editUsernameAllowed} false, measured). Keycloak ADDS this
 * permission to the conditions of the built-in name: in {@code IDP_REVIEW}, in {@code ACCOUNT} and in {@code
 * UPDATE_PROFILE}, the name is read-only — the one given by the identity provider, which the person does not
 * choose. {@link #ensure} is idempotent; applied when the realm is created ({@code
 * KeycloakTenantIdentityAdapter}) and reconciled on existing realms ({@code CliClientSync}).</p>
 */
public final class UsernameNotEditable {

    static final String USERNAME = "username";
    static final String USER = "user";
    static final String ADMIN = "admin";

    private UsernameNotEditable() {
    }

    /** Returns the changes made (empty: the realm was compliant). */
    public static List<String> ensure(RealmResource realm) {
        UPConfig config = realm.users().userProfile().getConfiguration();
        UPAttribute username = config == null || config.getAttributes() == null ? null : config.getAttribute(USERNAME);
        if (username == null) {
            // Without a username attribute in the configuration, Keycloak keeps its default rules; we do not create
            // the attribute blindly: to be reported.
            throw new IllegalStateException("user profile without a username attribute");
        }
        UPAttributePermissions permissions = username.getPermissions();
        Set<String> edit = permissions == null || permissions.getEdit() == null ? Set.of() : permissions.getEdit();
        if (!edit.contains(USER) && edit.contains(ADMIN)) {
            return List.of();
        }
        Set<String> view = permissions == null || permissions.getView() == null ? new LinkedHashSet<>(List.of(ADMIN, USER))
                : new LinkedHashSet<>(permissions.getView());
        view.add(ADMIN);
        username.setPermissions(new UPAttributePermissions(view, new LinkedHashSet<>(List.of(ADMIN))));
        realm.users().userProfile().update(config);
        return List.of("username: editing reserved for admin (was " + edit + ")");
    }
}

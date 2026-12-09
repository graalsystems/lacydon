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
 * Le NOM d'un compte d'un realm de locataire n'est jamais choisi par la personne elle-même (seconde revue de DK1,
 * 2026-12-07, ADR 0125). Le nom du principal Kerberos d'un utilisateur est celui de son compte Keycloak
 * ({@code ManagedKdcManager}, KG2b et DK1), et {@code auth_to_local} DEFAULT en fait un compte LOCAL Hadoop : un nom choisi
 * à la place de quelqu'un d'autre ouvrirait les fichiers de cet autre.
 *
 * <p>Or Keycloak 26 laisse la personne éditer son nom au PREMIER passage par un fournisseur d'identité du locataire
 * (« Review Profile » du flux {@code first broker login}, contexte {@code IDP_REVIEW} : {@code editUsernameCondition} ne
 * regarde que {@code registrationEmailAsUsername}, pas {@code editUsernameAllowed}) — mesuré par
 * {@code KeycloakFederationLiveTest#theUsernameIsNotChosenAtTheFirstBrokerLogin}. Le réglage du realm
 * {@code editUsernameAllowed} (faux par défaut) ne couvre que la console du compte.</p>
 *
 * <p>Correctif : la permission d'ÉDITION de l'attribut {@code username} du profil utilisateur déclaratif est réservée à
 * {@code admin} (l'API d'administration, celle de graal-api et du SCIM, qui CRÉE les comptes sous le nom qu'elle choisit ; renommer y était déjà refusé, {@code editUsernameAllowed} faux, mesuré). Keycloak AJOUTE cette permission aux conditions
 * du nom intégré : en {@code IDP_REVIEW}, en {@code ACCOUNT} et en {@code UPDATE_PROFILE}, le nom est en lecture seule —
 * celui que donne le fournisseur d'identité, que la personne ne choisit pas. {@link #ensure} est idempotent ; posé à la
 * création du realm ({@code KeycloakTenantIdentityAdapter}) et rapproché sur les realms existants
 * ({@code CliClientSync}).</p>
 */
public final class UsernameNotEditable {

    static final String USERNAME = "username";
    static final String USER = "user";
    static final String ADMIN = "admin";

    private UsernameNotEditable() {
    }

    /** Rend les changements faits (vide : le realm était conforme). */
    public static List<String> ensure(RealmResource realm) {
        UPConfig config = realm.users().userProfile().getConfiguration();
        UPAttribute username = config == null || config.getAttributes() == null ? null : config.getAttribute(USERNAME);
        if (username == null) {
            // Sans attribut username dans la configuration, Keycloak garde ses règles par défaut ; on ne crée pas
            // l'attribut à l'aveugle : à signaler.
            throw new IllegalStateException("profil utilisateur sans attribut username");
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
        return List.of("username : édition réservée à admin (était " + edit + ")");
    }
}

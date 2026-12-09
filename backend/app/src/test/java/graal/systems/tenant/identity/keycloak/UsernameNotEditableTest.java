package graal.systems.tenant.identity.keycloak;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.admin.client.resource.UserProfileResource;
import org.keycloak.representations.userprofile.config.UPAttribute;
import org.keycloak.representations.userprofile.config.UPAttributePermissions;
import org.keycloak.representations.userprofile.config.UPConfig;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;

/**
 * Seconde revue de DK1 (2026-12-07) : l'édition du nom des comptes d'un realm de locataire est réservée à {@code admin}. Le
 * comportement de Keycloak (lecture seule au premier courtage) est prouvé contre un vrai serveur par
 * {@code KeycloakFederationLiveTest#theUsernameIsNotChosenAtTheFirstBrokerLogin}.
 */
class UsernameNotEditableTest {

    private static RealmResource realm(UPConfig config) {
        RealmResource realm = Mockito.mock(RealmResource.class, Answers.RETURNS_DEEP_STUBS);
        Mockito.when(realm.users().userProfile().getConfiguration()).thenReturn(config);
        return realm;
    }

    private static UPConfig config(Set<String> view, Set<String> edit) {
        UPConfig config = new UPConfig();
        UPAttribute username = new UPAttribute("username");
        username.setPermissions(new UPAttributePermissions(view, edit));
        config.addOrReplaceAttribute(username);
        UPAttribute email = new UPAttribute("email");
        email.setPermissions(new UPAttributePermissions(Set.of("admin", "user"), Set.of("admin", "user")));
        config.addOrReplaceAttribute(email);
        return config;
    }

    @Test
    @DisplayName("le défaut de Keycloak (edit = admin, user) : edit = admin seul, view gardé, les autres attributs intacts, une écriture")
    void theDefaultBecomesAdminOnly() {
        RealmResource realm = realm(config(Set.of("admin", "user"), Set.of("admin", "user")));
        List<String> changes = UsernameNotEditable.ensure(realm);
        assertThat(changes).hasSize(1);
        ArgumentCaptor<UPConfig> written = ArgumentCaptor.forClass(UPConfig.class);
        UserProfileResource profile = realm.users().userProfile();
        Mockito.verify(profile).update(written.capture());
        UPAttribute username = written.getValue().getAttribute("username");
        assertThat(username.getPermissions().getEdit()).containsExactly("admin");
        assertThat(username.getPermissions().getView()).containsExactlyInAnyOrder("admin", "user");
        assertThat(written.getValue().getAttribute("email").getPermissions().getEdit()).containsExactlyInAnyOrder("admin", "user");
    }

    @Test
    @DisplayName("déjà conforme : rien n'est écrit (idempotent)")
    void conformIsLeftAlone() {
        RealmResource realm = realm(config(Set.of("admin", "user"), Set.of("admin")));
        assertThat(UsernameNotEditable.ensure(realm)).isEmpty();
        Mockito.verify(realm.users().userProfile(), Mockito.never()).update(any());
    }

    @Test
    @DisplayName("sans attribut username : refus nommé, rien d'écrit")
    void withoutUsernameAttributeIsRefused() {
        RealmResource realm = realm(new UPConfig());
        assertThatThrownBy(() -> UsernameNotEditable.ensure(realm)).isInstanceOf(IllegalStateException.class);
        Mockito.verify(realm.users().userProfile(), Mockito.never()).update(any());
    }
}

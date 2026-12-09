// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.keycloak;

import graal.systems.core.Tenant;
import graal.systems.core.User;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.UserResource;
import org.keycloak.admin.client.resource.UsersResource;
import org.keycloak.representations.idm.CredentialRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.mockito.ArgumentCaptor;
import reactor.test.StepVerifier;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Le mot de passe est facultatif au contrat (2026-10-29) : Keycloak 26 prend un `credential` SANS valeur pour un
 * hash importé (NPE sur `getHashIterations`, 500), donc `POST /users` sans mot de passe rendait
 * `USER_CREATION_FAILED`. Un `credential` ne part qu'à la création, et seulement avec une valeur.
 */
class KeycloakUserCredentialsTest {

    private final Keycloak keycloak = mock(Keycloak.class, RETURNS_DEEP_STUBS);
    private final UsersResource users = mock(UsersResource.class);

    private static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("t");
        tenant.setRealm("r");
        return tenant;
    }

    private static User user(String password) {
        User user = new User();
        user.setUsername("claire");
        user.setPassword(password);
        user.setRemoteUserId("kc-u");
        return user;
    }

    private UserRepresentation created(String password) {
        when(this.keycloak.realms().realm("r").users()).thenReturn(this.users);
        when(this.users.create(any())).thenReturn(Response.status(201).build());
        UserRepresentation found = new UserRepresentation();
        found.setId("kc-u");
        when(this.users.search("claire")).thenReturn(List.of(found));

        StepVerifier.create(new KeycloakRemoteUserRegistryAdapter(this.keycloak).createUser(tenant(), user(password)))
                .expectNextMatches(u -> "kc-u".equals(u.getRemoteUserId()))
                .verifyComplete();
        ArgumentCaptor<UserRepresentation> sent = ArgumentCaptor.forClass(UserRepresentation.class);
        verify(this.users).create(sent.capture());
        return sent.getValue();
    }

    @Test
    void aUserWithoutPasswordIsCreatedWithoutCredential() {
        assertThat(created(null).getCredentials()).isNullOrEmpty();
    }

    @Test
    void aBlankPasswordIsNoPassword() {
        assertThat(created("  ").getCredentials()).isNullOrEmpty();
    }

    @Test
    void aPasswordIsSentAsANonTemporaryCredential() {
        List<CredentialRepresentation> credentials = created("s3cret-local").getCredentials();
        assertThat(credentials).hasSize(1);
        assertThat(credentials.getFirst().getType()).isEqualTo(CredentialRepresentation.PASSWORD);
        assertThat(credentials.getFirst().getValue()).isEqualTo("s3cret-local");
        assertThat(credentials.getFirst().isTemporary()).isFalse();
    }

    @Test
    void anUpdateOfAUserGoneFromKeycloakIsANamedError() {
        UserResource resource = mock(UserResource.class);
        when(this.keycloak.realms().realm("r").users().get("kc-u")).thenReturn(resource);
        org.mockito.Mockito.doThrow(new jakarta.ws.rs.ProcessingException(new jakarta.ws.rs.NotFoundException()))
                .when(resource).update(any());

        StepVerifier.create(new KeycloakRemoteUserRegistryAdapter(this.keycloak).updateUser(tenant(), user(null)))
                .expectErrorMatches(e -> e.getMessage().contains("EXTERNAL_USER_NOT_FOUND"))
                .verify();
    }

    @Test
    void anUpdateNeverCarriesACredential() {
        UserResource resource = mock(UserResource.class);
        when(this.keycloak.realms().realm("r").users().get("kc-u")).thenReturn(resource);

        StepVerifier.create(new KeycloakRemoteUserRegistryAdapter(this.keycloak).updateUser(tenant(), user("s3cret-local")))
                .expectNextCount(1)
                .verifyComplete();
        ArgumentCaptor<UserRepresentation> sent = ArgumentCaptor.forClass(UserRepresentation.class);
        verify(resource).update(sent.capture());
        assertThat(sent.getValue().getCredentials()).isNullOrEmpty();
        assertThat(sent.getValue().getUsername()).isEqualTo("claire");
    }
}

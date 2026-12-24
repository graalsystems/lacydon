// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.keycloak;

import graal.systems.core.Identity;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.ClientResource;
import reactor.test.StepVerifier;

import java.util.List;

import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Deleting a user or an identity whose Keycloak account has already disappeared (2026-10-05, same rule as
 * applications): the goal is reached on the Keycloak side, the deletion carries on. Before, the resource could
 * never be deleted again. Any other refusal remains an explicit error.
 */
class AlreadyGoneFromKeycloakTest {

    private final Keycloak keycloak = mock(Keycloak.class, RETURNS_DEEP_STUBS);

    private Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("t");
        tenant.setRealm("r");
        return tenant;
    }

    private static User user() {
        User user = new User();
        user.setId("u");
        user.setUsername("claire");
        user.setRemoteUserId("kc-u");
        return user;
    }

    private static Identity identity(String remoteId) {
        Identity identity = new Identity();
        identity.setId("i");
        identity.setName("runner");
        identity.setRemoteIdentityId(remoteId);
        return identity;
    }

    @Test
    void aUserAnsweredWith404IsDeleted() {
        when(this.keycloak.realms().realm("r").users().delete("kc-u")).thenReturn(Response.status(404).build());
        StepVerifier.create(new KeycloakRemoteUserRegistryAdapter(this.keycloak).deleteUser(tenant(), user())).verifyComplete();
    }

    @Test
    void aUserWhoseCallThrowsNotFoundIsDeleted() {
        when(this.keycloak.realms().realm("r").users().delete("kc-u")).thenThrow(new ProcessingException(new NotFoundException()));
        StepVerifier.create(new KeycloakRemoteUserRegistryAdapter(this.keycloak).deleteUser(tenant(), user())).verifyComplete();
    }

    @Test
    void anotherUserRefusalStaysAnError() {
        when(this.keycloak.realms().realm("r").users().delete("kc-u")).thenReturn(Response.status(409).build());
        StepVerifier.create(new KeycloakRemoteUserRegistryAdapter(this.keycloak).deleteUser(tenant(), user()))
                .expectErrorMatches(e -> e.getMessage().contains("USER_DELETION_FAILED")).verify();
    }

    @Test
    void anIdentityAlreadyGoneIsDeleted() {
        ClientResource client = mock(ClientResource.class);
        when(this.keycloak.realms().realm("r").clients().get("kc-i")).thenReturn(client);
        doThrow(new NotFoundException()).when(client).remove();
        StepVerifier.create(new KeycloakRemoteIdentityRegistryAdapter(this.keycloak).deleteIdentity(tenant(), identity("kc-i"))).verifyComplete();
    }

    @Test
    void anIdentityNotFoundByClientIdIsDeleted() {
        when(this.keycloak.realms().realm("r").clients().findByClientId("i")).thenReturn(List.of());
        StepVerifier.create(new KeycloakRemoteIdentityRegistryAdapter(this.keycloak).deleteIdentity(tenant(), identity(null))).verifyComplete();
    }

    @Test
    void anotherIdentityRefusalStaysAnError() {
        ClientResource client = mock(ClientResource.class);
        when(this.keycloak.realms().realm("r").clients().get("kc-i")).thenReturn(client);
        doThrow(new ClientErrorException(409)).when(client).remove();
        StepVerifier.create(new KeycloakRemoteIdentityRegistryAdapter(this.keycloak).deleteIdentity(tenant(), identity("kc-i")))
                .expectErrorMatches(e -> e.getMessage().contains("IDENTITY_DELETION_FAILED")).verify();
    }
}

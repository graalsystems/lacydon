// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.keycloak;

import graal.systems.core.Tenant;
import graal.systems.core.Application;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.ProcessingException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.ClientsResource;
import org.keycloak.representations.idm.ClientRepresentation;
import reactor.test.StepVerifier;

import java.util.List;

import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Deleting an application whose Keycloak client has already disappeared (2026-10-03): 500 before, hence an
 * application that could NEVER be deleted again. The absent client is the goal reached: WARN and
 * carry on. Any other refusal from Keycloak, or an ambiguity, remains an explicit error.
 */
class ApplicationClientDeletionTest {

    private Keycloak keycloak;
    private ClientsResource clients;
    private KeycloakRemoteApplicationRegistryAdapter adapter;
    private final Tenant tenant = new Tenant();

    @BeforeEach
    void setUp() {
        this.keycloak = mock(Keycloak.class, RETURNS_DEEP_STUBS);
        this.clients = mock(ClientsResource.class, RETURNS_DEEP_STUBS);
        when(this.keycloak.realms().realm("r").clients()).thenReturn(this.clients);
        this.adapter = new KeycloakRemoteApplicationRegistryAdapter(this.keycloak);
        this.tenant.setId("t");
        this.tenant.setRealm("r");
    }

    private org.keycloak.admin.client.resource.ClientResource client(String id) {
        org.keycloak.admin.client.resource.ClientResource client = mock(org.keycloak.admin.client.resource.ClientResource.class);
        when(this.clients.get(id)).thenReturn(client);
        return client;
    }

    private static Application application(String remoteId) {
        Application a = new Application();
        a.setId("app-1");
        a.setName("agent");
        a.setRemoteApplicationId(remoteId);
        return a;
    }

    @Test
    void aClientAlreadyGoneByIdIsADeletion() {
        org.keycloak.admin.client.resource.ClientResource client = client("kc-1");
        doThrow(new ProcessingException(new NotFoundException())).when(client).remove();
        StepVerifier.create(this.adapter.deleteApplication(this.tenant, application("kc-1"))).verifyComplete();
    }

    @Test
    void aBareNotFoundIsADeletionToo() {
        org.keycloak.admin.client.resource.ClientResource client = client("kc-1");
        doThrow(new NotFoundException()).when(client).remove();
        StepVerifier.create(this.adapter.deleteApplication(this.tenant, application("kc-1"))).verifyComplete();
    }

    @Test
    void noClientByClientIdIsADeletion() {
        when(this.clients.findByClientId("app-1")).thenReturn(List.of());
        StepVerifier.create(this.adapter.deleteApplication(this.tenant, application(null))).verifyComplete();
    }

    @Test
    void severalClientsStayAnError() {
        ClientRepresentation a = new ClientRepresentation();
        a.setClientId("app-1");
        ClientRepresentation b = new ClientRepresentation();
        b.setClientId("APP-1");
        when(this.clients.findByClientId("app-1")).thenReturn(List.of(a, b));
        StepVerifier.create(this.adapter.deleteApplication(this.tenant, application(null)))
                .expectErrorMatches(e -> e.getMessage().contains("APPLICATION_DELETION_FAILED")).verify();
    }

    @Test
    void anotherKeycloakRefusalStaysAnError() {
        org.keycloak.admin.client.resource.ClientResource client = client("kc-1");
        doThrow(new ClientErrorException(409)).when(client).remove();
        StepVerifier.create(this.adapter.deleteApplication(this.tenant, application("kc-1")))
                .expectErrorMatches(e -> e.getMessage().contains("APPLICATION_DELETION_FAILED")).verify();
    }
}

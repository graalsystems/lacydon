// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.keycloak;

import graal.systems.core.Tenant;
import graal.systems.iam.IdentityProvider;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.IdentityProviderResource;
import org.keycloak.representations.idm.IdentityProviderRepresentation;
import org.mockito.ArgumentCaptor;
import reactor.test.StepVerifier;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Ce que Keycloak reçoit d'un PATCH de fournisseur d'identité (2026-10-05). */
class IdentityProviderKeycloakUpdateTest {

    private final Keycloak keycloak = mock(Keycloak.class, RETURNS_DEEP_STUBS);
    private final IdentityProviderResource resource = mock(IdentityProviderResource.class);
    private final KeycloakRemoteIdentityProviderRegistryAdapter adapter = new KeycloakRemoteIdentityProviderRegistryAdapter(this.keycloak);

    private Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("t");
        tenant.setRealm("r");
        when(this.keycloak.realms().realm("r").identityProviders().get("idp-1")).thenReturn(this.resource);
        return tenant;
    }

    private static IdentityProvider idp() {
        IdentityProvider idp = new IdentityProvider();
        idp.setId("idp-1");
        idp.setName("Nouveau nom");
        idp.setClientId("client-2");
        idp.setClientSecret("secret-2");
        return idp;
    }

    @Test
    void theNewClientAndNameReachKeycloakAndTheRestOfItsConfigStays() {
        Tenant tenant = tenant();
        IdentityProviderRepresentation existing = new IdentityProviderRepresentation();
        existing.setAlias("idp-1");
        existing.setConfig(Map.of("clientId", "client-1", "clientSecret", "secret-1", "useJwksUrl", "true"));
        when(this.resource.toRepresentation()).thenReturn(existing);

        StepVerifier.create(this.adapter.updateIdentityProvider(tenant, idp())).verifyComplete();

        ArgumentCaptor<IdentityProviderRepresentation> sent = ArgumentCaptor.forClass(IdentityProviderRepresentation.class);
        verify(this.resource).update(sent.capture());
        assertThat(sent.getValue().getDisplayName()).isEqualTo("Nouveau nom");
        assertThat(sent.getValue().getConfig()).containsEntry("clientId", "client-2").containsEntry("clientSecret", "secret-2")
                .containsEntry("useJwksUrl", "true");
    }

    @Test
    void aChangedDiscoveryUrlIsImportedAgainSoItsEndpointsFollow() {
        Tenant tenant = tenant();
        IdentityProviderRepresentation existing = new IdentityProviderRepresentation();
        existing.setAlias("idp-1");
        existing.setConfig(Map.of("clientId", "client-1", "authorizationUrl", "https://ancien.example/auth", "useJwksUrl", "true"));
        when(this.resource.toRepresentation()).thenReturn(existing);
        String discovery = "https://nouveau.example/realms/x/.well-known/openid-configuration";
        when(this.keycloak.realms().realm("r").identityProviders().importFrom(Map.of("providerId", "oidc", "fromUrl", discovery)))
                .thenReturn(Map.of("authorizationUrl", "https://nouveau.example/auth", "tokenUrl", "https://nouveau.example/token"));
        IdentityProvider idp = idp();
        idp.setType("keycloak-oidc");
        graal.systems.core.Metadata metadata = new graal.systems.core.Metadata();
        metadata.set("discovery_url", discovery);
        idp.setMetadata(metadata);

        StepVerifier.create(this.adapter.updateIdentityProvider(tenant, idp)).verifyComplete();

        ArgumentCaptor<IdentityProviderRepresentation> sent = ArgumentCaptor.forClass(IdentityProviderRepresentation.class);
        verify(this.resource).update(sent.capture());
        assertThat(sent.getValue().getConfig()).containsEntry("authorizationUrl", "https://nouveau.example/auth")
                .containsEntry("tokenUrl", "https://nouveau.example/token").containsEntry("useJwksUrl", "true");
    }

    @Test
    void aKeycloakFailureIsNamedAndNeverCarriesTheSecret() {
        Tenant tenant = tenant();
        when(this.resource.toRepresentation()).thenReturn(new IdentityProviderRepresentation());
        doThrow(new jakarta.ws.rs.ProcessingException("refusé")).when(this.resource).update(org.mockito.ArgumentMatchers.any());

        StepVerifier.create(this.adapter.updateIdentityProvider(tenant, idp()))
                .expectErrorMatches(e -> e.getMessage().contains("IDENTITY_PROVIDER_UPDATE_FAILED") && !e.getMessage().contains("secret-2"))
                .verify();
    }
}

// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.domain;

import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.iam.IdentityProvider;
import graal.systems.iam.adapter.LocalIdentityProviderRepositoryAdapter;
import graal.systems.iam.adapter.RemoteIdentityProviderRegistryAdapter;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Pas de dérive silencieuse entre la base et Keycloak (2026-10-05) : un PATCH qui change ce que Keycloak porte
 * (nom affiché, identifiant ou secret client) lui est reporté d'abord ; s'il échoue, rien n'est écrit ; le type
 * ne se change pas en place ; un PATCH de la seule description ne sollicite pas Keycloak.
 */
class IdentityProviderKeycloakSyncTest {

    private final LocalIdentityProviderRepositoryAdapter local = mock(LocalIdentityProviderRepositoryAdapter.class);
    private final RemoteIdentityProviderRegistryAdapter keycloak = mock(RemoteIdentityProviderRegistryAdapter.class);
    private final RbacService rbac = mock(RbacService.class);
    private final IdentityProviderManager manager = new IdentityProviderManager(new DefaultInstantFactory(), this.local, this.keycloak, this.rbac);
    private final Tenant tenant = new Tenant();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.tenant.setId("t");
        when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenAnswer(call -> call.getArgument(4));
        when(this.local.updateIdentityProvider(any(), any())).thenAnswer(call -> Mono.just(call.getArgument(1)));
    }

    private static IdentityProvider idp(String name, String clientId, String secret) {
        IdentityProvider idp = new IdentityProvider();
        idp.setId("idp-1");
        idp.setType("oidc");
        idp.setName(name);
        idp.setClientId(clientId);
        idp.setClientSecret(secret);
        // F8.8 (2026-10-10) : un OIDC exige sa découverte (ou ses URL) pour être créé.
        graal.systems.core.Metadata metadata = new graal.systems.core.Metadata();
        metadata.set("discovery_url", "https://idp.example/.well-known/openid-configuration");
        idp.setMetadata(metadata);
        return idp;
    }

    @Test
    void aDescriptionOnlyPatchDoesNotCallKeycloak() {
        IdentityProvider after = idp("n", "c", null);
        after.setDescription("décrit");
        StepVerifier.create(this.manager.updateIdentityProvider(this.tenant, idp("n", "c", "s"), after)).expectNextCount(1).verifyComplete();
        verify(this.keycloak, never()).updateIdentityProvider(any(), any());
    }

    @Test
    void aNewClientIsCarriedToKeycloakFirst() {
        when(this.keycloak.updateIdentityProvider(any(), any())).thenReturn(Mono.empty());
        StepVerifier.create(this.manager.updateIdentityProvider(this.tenant, idp("n", "c", "s"), idp("n", "c2", "s2"))).expectNextCount(1).verifyComplete();
        verify(this.keycloak).updateIdentityProvider(any(), any());
        verify(this.local).updateIdentityProvider(any(), any());
    }

    @Test
    void aKeycloakFailureWritesNothing() {
        when(this.keycloak.updateIdentityProvider(any(), any())).thenReturn(Mono.error(
                graal.systems.iam.StandardErrorCodes.IDENTITY_PROVIDER_UPDATE_FAILED.wrapAsException("idp-1")));
        StepVerifier.create(this.manager.updateIdentityProvider(this.tenant, idp("n", "c", "s"), idp("renommé", "c", null)))
                .expectErrorMatches(e -> e.getMessage().contains("IDENTITY_PROVIDER_UPDATE_FAILED")).verify();
        verify(this.local, never()).updateIdentityProvider(any(), any());
    }

    @Test
    void theTypeIsImmutable() {
        IdentityProvider after = idp("n", "c", null);
        after.setType("saml");
        StepVerifier.create(this.manager.updateIdentityProvider(this.tenant, idp("n", "c", "s"), after))
                .expectErrorMatches(e -> e.getMessage().contains("IDENTITY_PROVIDER_TYPE_IMMUTABLE")).verify();
        verify(this.keycloak, never()).updateIdentityProvider(any(), any());
        verify(this.local, never()).updateIdentityProvider(any(), any());
    }

    @Test
    void aFailedDatabaseWriteRemovesTheKeycloakProvider() {
        when(this.keycloak.createIdentityProvider(any(), any())).thenAnswer(call -> Mono.just(call.getArgument(1)));
        when(this.keycloak.deleteIdentityProvider(any(), any())).thenReturn(Mono.empty());
        when(this.local.createIdentityProvider(any(), any())).thenReturn(Mono.error(new IllegalStateException("base indisponible")));
        StepVerifier.create(this.manager.createIdentityProvider(this.tenant, idp("n", "c", "s")))
                .expectErrorMessage("base indisponible").verify();
        verify(this.keycloak).deleteIdentityProvider(any(), any());
    }

    @Test
    void aMissingClientSecretIsNamedBeforeKeycloak() {
        StepVerifier.create(this.manager.createIdentityProvider(this.tenant, idp("n", "c", null)))
                // F8.8 : le manque est nommé par le contrôle de forme du type (400 IDENTITY_PROVIDER_INVALID).
                .expectErrorMatches(e -> e.getMessage().contains("IDENTITY_PROVIDER_INVALID") && e.getMessage().contains("client_secret")).verify();
        verify(this.keycloak, never()).createIdentityProvider(any(), any());
    }
}

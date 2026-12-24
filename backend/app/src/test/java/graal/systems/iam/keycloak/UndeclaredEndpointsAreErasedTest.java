package graal.systems.iam.keycloak;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.iam.IdentityProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.IdentityProviderResource;
import org.keycloak.representations.idm.IdentityProviderRepresentation;
import org.mockito.ArgumentCaptor;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** An endpoint the provider no longer names does not survive in the realm, even when the discovery document has none. */
class UndeclaredEndpointsAreErasedTest {

    @Test
    @DisplayName("update: the endpoints come from the discovery document and the provider's keys, never from what was there")
    void previousEndpointsAreNotKept() {
        Keycloak keycloak = mock(Keycloak.class, RETURNS_DEEP_STUBS);
        IdentityProviderResource resource = mock(IdentityProviderResource.class);
        IdentityProviderRepresentation current = new IdentityProviderRepresentation();
        Map<String, String> configuration = new HashMap<>();
        for (String key : new String[]{"authorizationUrl", "tokenUrl", "issuer", "userInfoUrl", "logoutUrl", "jwksUrl"}) {
            configuration.put(key, "https://elsewhere.example/" + key);
        }
        configuration.put("useJwksUrl", "true");
        configuration.put("guiOrder", "1");
        current.setConfig(configuration);
        when(resource.toRepresentation()).thenReturn(current);
        when(keycloak.realms().realm("r").identityProviders().get("p")).thenReturn(resource);
        when(keycloak.realms().realm("r").identityProviders().importFrom(any()))
                .thenReturn(Map.of("authorizationUrl", "https://sso.example/auth", "tokenUrl", "https://sso.example/token"));

        Tenant tenant = new Tenant();
        tenant.setId("t");
        tenant.setRealm("r");
        IdentityProvider provider = new IdentityProvider();
        provider.setId("p");
        provider.setType("oidc");
        provider.setName("SSO");
        provider.setClientId("c");
        provider.setClientSecret("s");
        Metadata metadata = new Metadata();
        metadata.set("discovery_url", "https://sso.example/.well-known/openid-configuration");
        provider.setMetadata(metadata);

        new KeycloakRemoteIdentityProviderRegistryAdapter(keycloak).updateIdentityProvider(tenant, provider).block();

        ArgumentCaptor<IdentityProviderRepresentation> sent = ArgumentCaptor.forClass(IdentityProviderRepresentation.class);
        verify(resource).update(sent.capture());
        assertThat(sent.getValue().getConfig())
                .containsEntry("authorizationUrl", "https://sso.example/auth")
                .containsEntry("tokenUrl", "https://sso.example/token")
                .containsEntry("guiOrder", "1")
                .doesNotContainKeys("issuer", "userInfoUrl", "logoutUrl", "jwksUrl", "useJwksUrl");
    }
}

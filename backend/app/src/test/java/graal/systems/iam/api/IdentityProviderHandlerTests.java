package graal.systems.iam.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.iam.ApiConfiguration;
import graal.systems.iam.IdentityProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static org.mockito.Mockito.when;

// S1: in Boot 4, the WebTestClient bean no longer comes from an implicit ContextCustomizer;
// WebTestClientAutoConfiguration must be imported through @AutoConfigureWebTestClient.
@AutoConfigureWebTestClient
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {RestApiConfig.class, ApiConfiguration.class})
public class IdentityProviderHandlerTests extends BaseHandlerTests {

    @Autowired
    private WebTestClient webTestClient;

    @LocalServerPort
    private int port;

    private Tenant tenant;

    @BeforeEach
    public void before() {
        Mockito.reset(this.tenantWebArgumentResolver, this.identityProviderManagerInputPort);
        this.tenant = new Tenant();
        Mockito.when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(tenant));
    }

    @AfterEach
    public void after() {
        Mockito.verify(this.tenantWebArgumentResolver).getTenant(Mockito.any());
        Mockito.verifyNoMoreInteractions(this.tenantWebArgumentResolver, this.identityProviderManagerInputPort);
    }

    @Test
    @DisplayName("Update a identity provider by id, as JSON")
    public void updateIdentityProviderById_json() {

        // Given
        IdentityProvider identityProvider = new IdentityProvider();
        identityProvider.setId("identity1");
        identityProvider.setName("XXXXXXX");
        Metadata identityproviderMetadata = new Metadata();
        identityproviderMetadata.set("hint", "example");
        identityProvider.setMetadata(identityproviderMetadata);

        IdentityProvider newIdentityProvider = new IdentityProvider();
        newIdentityProvider.setId("identity1");
        newIdentityProvider.setName("new name 1");
        Metadata newIdentityProviderMetadata = new Metadata();
        newIdentityProviderMetadata.set("hint", "example");
        newIdentityProvider.setMetadata(newIdentityProviderMetadata);

        when(this.identityProviderManagerInputPort.findIdentityProviderById(this.tenant, "identity1")).thenReturn(Mono.just(identityProvider));
        when(this.identityProviderManagerInputPort.updateIdentityProvider(this.tenant, identityProvider, newIdentityProvider)).thenReturn(Mono.just(newIdentityProvider));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .patch()
                .uri(getBase() + "/identity-providers/identity1")
                .contentType(Constants.DATA_PATCH)
                .accept(Constants.DATA_IDENTITY_PROVIDER)
                .bodyValue("""
                        [
                            {
                                "op":"replace",
                                "value":"new name 1",
                                "path":"/name"
                            }
                        ]
                        """)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_IDENTITY_PROVIDER)
                .expectBody().json("""
                        {
                            "created":null,
                            "description":null,
                            "metadata": {
                                "hint":"example"
                            },
                            "id":"identity1",
                            "name":"new name 1",
                            "updated":null
                        }
                        """);
        Mockito.verify(this.identityProviderManagerInputPort).findIdentityProviderById(this.tenant, "identity1");
        Mockito.verify(this.identityProviderManagerInputPort).updateIdentityProvider(this.tenant, identityProvider, newIdentityProvider);
    }

    @Test
    @DisplayName("Find an identity provider by name, as JSON")
    public void findIdentityById_json() {

        // Given
        IdentityProvider identityProvider = new IdentityProvider();
        identityProvider.setType("azure-identity");
        identityProvider.setName("admin-im");
        Metadata identityProviderMetadata = new Metadata();
        identityProviderMetadata.set("resourceID", "theresourceid");
        identityProviderMetadata.set("clientID", "theclientid");
        identityProvider.setMetadata(identityProviderMetadata);

        when(this.identityProviderManagerInputPort.findIdentityProviderById(this.tenant, "admin-im")).thenReturn(Mono.just(identityProvider));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/identity-providers/admin-im")
                .accept(Constants.DATA_IDENTITY_PROVIDER)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_IDENTITY_PROVIDER)
                .expectBody().json("""
                        {
                            "created":null,
                            "description":null,
                            "metadata": {
                                "resourceID":"theresourceid",
                                "clientID":"theclientid"
                            },
                            "name":"admin-im",
                            "type":"azure-identity",
                            "updated":null
                        }
                        """);
        Mockito.verify(this.identityProviderManagerInputPort).findIdentityProviderById(this.tenant, "admin-im");
    }


    @Test
    @DisplayName("Find an identity provider by name but not found, as JSON")
    public void findIdentityProviderByIdNotFound_json() {

        // Given
        when(this.identityProviderManagerInputPort.findIdentityProviderById(this.tenant, "admin-im")).thenReturn(Mono.empty());

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/identity-providers/admin-im")
                .accept(Constants.DATA_IDENTITY_PROVIDER)
                .exchange();

        // Then
        actions
                .expectStatus().isNotFound()
                .expectHeader().contentType(Constants.DATA_ERROR)
                .expectBody().json("""
                        {
                            "code":"IDENTITY_NOT_FOUND",
                            "message":"Identity admin-im doesn't exist"
                        }
                        """);
        Mockito.verify(this.identityProviderManagerInputPort).findIdentityProviderById(this.tenant, "admin-im");
    }

    @Test
    @DisplayName("Find all identities, as JSON")
    public void findIdentities_json() {

        // Given
        IdentityProvider identityProvider = new IdentityProvider();
        identityProvider.setType("azure-identity");
        identityProvider.setName("admin-im");
        Metadata identityMetadata = new Metadata();
        identityMetadata.set("resourceID", "theresourceid");
        identityMetadata.set("clientID", "theclientid");
        identityProvider.setMetadata(identityMetadata);
        when(this.identityProviderManagerInputPort.findIdentityProviders(this.tenant)).thenReturn(Flux.just(identityProvider));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/identity-providers")
                .accept(Constants.DATA_IDENTITY_PROVIDER)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_IDENTITY_PROVIDER)
                .expectBody().json("""
                        [
                            {
                                "created":null,
                                "description":null,
                                "metadata": {
                                    "resourceID":"theresourceid",
                                    "clientID":"theclientid"
                                },
                                "name":"admin-im",
                                "type":"azure-identity",
                                "updated":null
                            }
                        ]
                        """);
        Mockito.verify(this.identityProviderManagerInputPort).findIdentityProviders(this.tenant);
    }

    private String getBase() {
        return Constants.V1;
    }
}

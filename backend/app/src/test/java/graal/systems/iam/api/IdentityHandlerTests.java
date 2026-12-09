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

import graal.systems.app.testing.TestAuthentication;
import graal.systems.core.Identity;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.iam.ApiConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static org.mockito.Mockito.when;

// S1 : en Boot 4, le bean WebTestClient ne vient plus d'un ContextCustomizer implicite ;
// il faut importer WebTestClientAutoConfiguration par @AutoConfigureWebTestClient.
@AutoConfigureWebTestClient
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {RestApiConfig.class, ApiConfiguration.class})
@Import({IdentityHandlerTests.IamJson.class, TestAuthentication.class})
public class IdentityHandlerTests extends BaseHandlerTests {

    /**
     * Les mixins de l'application ({@code IdentityMixin} : le secret en vue Internal seulement) —
     * sans eux, une reponse sous indice de vue ne serialise rien ({@code DEFAULT_VIEW_INCLUSION}
     * est faux par defaut en Jackson 3), et le test ne verrait pas ce que la console recoit.
     */
    @TestConfiguration
    static class IamJson {
        @Bean
        JsonMapperBuilderCustomizer iamTestJsonMapperBuilderCustomizer() {
            return graal.systems.iam.json.CoreJacksonConfigurer::configure;
        }
    }

    @Autowired
    private WebTestClient webTestClient;

    @LocalServerPort
    private int port;

    private Tenant tenant;

    @BeforeEach
    public void before() {
        Mockito.reset(this.tenantWebArgumentResolver, this.identityManagerInputPort);
        this.tenant = new Tenant();
        Mockito.when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(tenant));
    }

    @AfterEach
    public void after() {
        Mockito.verify(this.tenantWebArgumentResolver).getTenant(Mockito.any());
        Mockito.verifyNoMoreInteractions(this.tenantWebArgumentResolver, this.identityManagerInputPort);
    }

    @Test
    @DisplayName("Update a identity by id, as JSON")
    public void updateIdentityById_json() {

        // Given
        Identity identity = new Identity();
        identity.setId("identity1");
        identity.setName("XXXXXXX");
        Metadata identityMetadata = new Metadata();
        identityMetadata.set("hint", "example");
        identity.setMetadata(identityMetadata);

        Identity newIdentity = new Identity();
        newIdentity.setId("identity1");
        newIdentity.setName("new name 1");
        Metadata newIdentityMetadata = new Metadata();
        newIdentityMetadata.set("hint", "example");
        newIdentity.setMetadata(newIdentityMetadata);

        when(this.identityManagerInputPort.findIdentityById(this.tenant, "identity1")).thenReturn(Mono.just(identity));
        when(this.identityManagerInputPort.updateIdentity(this.tenant, identity, newIdentity)).thenReturn(Mono.just(newIdentity));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .patch()
                .uri(getBase() + "/identities/identity1")
                .contentType(Constants.DATA_PATCH)
                .accept(Constants.DATA_IDENTITY)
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
        // La vue des lectures (revue du 2026-10-25) : metadata, interne, n'est plus rendue à un non-admin.
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_IDENTITY)
                .expectBody().json("""
                        {
                            "created":null,
                            "description":null,
                            "id":"identity1",
                            "name":"new name 1",
                            "updated":null
                        }
                        """)
                .jsonPath("$.metadata").doesNotExist();
        Mockito.verify(this.identityManagerInputPort).findIdentityById(this.tenant, "identity1");
        Mockito.verify(this.identityManagerInputPort).updateIdentity(this.tenant, identity, newIdentity);
    }

    @Test
    @DisplayName("Find an identity by name, as JSON")
    public void findIdentityById_json() {

        // Given
        Identity identity = new Identity();
        identity.setType("azure-identity");
        identity.setName("admin-im");
        Metadata identityMetadata = new Metadata();
        identityMetadata.set("resourceID", "theresourceid");
        identityMetadata.set("clientID", "theclientid");
        identity.setMetadata(identityMetadata);

        when(this.identityManagerInputPort.findIdentityById(this.tenant, "admin-im")).thenReturn(Mono.just(identity));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/identities/admin-im")
                .accept(Constants.DATA_IDENTITY)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_IDENTITY)
                .expectBody()
                // Un appelant NON admin : metadata est en vue Internal (IdentityMixin), il ne la voit pas.
                .jsonPath("$.metadata").doesNotExist()
                .json("""
                        {
                            "created":null,
                            "description":null,
                            "name":"admin-im",
                            "type":"azure-identity",
                            "updated":null
                        }
                        """);
        Mockito.verify(this.identityManagerInputPort).findIdentityById(this.tenant, "admin-im");
    }


    @Test
    @DisplayName("Find an identity by name but not found, as JSON")
    public void findIdentityByIdNotFound_json() {

        // Given
        when(this.identityManagerInputPort.findIdentityById(this.tenant, "admin-im")).thenReturn(Mono.empty());

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/identities/admin-im")
                .accept(Constants.DATA_IDENTITY)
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
        Mockito.verify(this.identityManagerInputPort).findIdentityById(this.tenant, "admin-im");
    }

    @Test
    @DisplayName("Find all identities, as JSON")
    public void findIdentities_json() {

        // Given
        Identity identity = new Identity();
        identity.setType("azure-identity");
        identity.setName("admin-im");
        Metadata identityMetadata = new Metadata();
        identityMetadata.set("resourceID", "theresourceid");
        identityMetadata.set("clientID", "theclientid");
        identity.setMetadata(identityMetadata);
        when(this.identityManagerInputPort.findIdentities(this.tenant)).thenReturn(Flux.just(identity));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/identities")
                .accept(Constants.DATA_IDENTITY)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_IDENTITY)
                .expectBody()
                // Un appelant NON admin : metadata est en vue Internal (IdentityMixin), il ne la voit pas.
                .jsonPath("$[0].metadata").doesNotExist()
                .json("""
                        [
                            {
                                "created":null,
                                "description":null,
                                "name":"admin-im",
                                "type":"azure-identity",
                                "updated":null
                            }
                        ]
                        """);
        Mockito.verify(this.identityManagerInputPort).findIdentities(this.tenant);
    }

    @Test
    @DisplayName("Rotate the secret of an identity (rotateIdentitySecret) : 200 et le NOUVEAU secret, rendu une fois")
    public void rotateIdentitySecret_json() {

        // Given
        Identity rotated = new Identity();
        rotated.setId("identity1");
        rotated.setName("previsions-runner");
        rotated.setSecret("nouveau-secret-en-clair");
        when(this.identityManagerInputPort.rotateIdentitySecret(this.tenant, "identity1")).thenReturn(Mono.just(rotated));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .post()
                .uri(getBase() + "/identities/identity1/secret")
                .accept(Constants.DATA_IDENTITY)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_IDENTITY)
                .expectBody()
                .jsonPath("$.id").isEqualTo("identity1")
                .jsonPath("$.secret").isEqualTo("nouveau-secret-en-clair");
        Mockito.verify(this.identityManagerInputPort).rotateIdentitySecret(this.tenant, "identity1");
    }

    @Test
    @DisplayName("Rotate the secret of an unknown identity : 404 IDENTITY_NOT_FOUND")
    public void rotateIdentitySecretNotFound_json() {

        // Given
        when(this.identityManagerInputPort.rotateIdentitySecret(this.tenant, "inconnue")).thenReturn(Mono.empty());

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .post()
                .uri(getBase() + "/identities/inconnue/secret")
                .accept(Constants.DATA_IDENTITY)
                .exchange();

        // Then
        actions
                .expectStatus().isNotFound()
                .expectHeader().contentType(Constants.DATA_ERROR)
                .expectBody().json("""
                        {
                            "code":"IDENTITY_NOT_FOUND",
                            "message":"Identity inconnue doesn't exist"
                        }
                        """);
        Mockito.verify(this.identityManagerInputPort).rotateIdentitySecret(this.tenant, "inconnue");
    }

    private String getBase() {
        return Constants.V1;
    }
}

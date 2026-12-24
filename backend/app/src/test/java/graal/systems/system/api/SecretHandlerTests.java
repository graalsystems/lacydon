package graal.systems.system.api;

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

import graal.systems.system.ApiConfiguration;
import graal.systems.core.Secret;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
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
public class SecretHandlerTests extends BaseHanderTests {

    @Autowired
    private WebTestClient webTestClient;

    @LocalServerPort
    private int port;

    private Tenant tenant;

    @BeforeEach
    public void before() {
        Mockito.reset(this.tenantWebArgumentResolver);
        this.tenant = new Tenant();
        Mockito.when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(tenant));
    }

    @AfterEach
    public void after() {
        Mockito.verify(this.tenantWebArgumentResolver).getTenant(Mockito.any());
        Mockito.verifyNoMoreInteractions(this.tenantWebArgumentResolver);
    }

    @Test
    @DisplayName("Find an secret by id, as JSON")
    public void findSecretById_json() {

        // Given
        Secret secret = new Secret();
        secret.setId("adminkey");
        secret.setData("XXXXXXX");
        Metadata secretMetadata = new Metadata();
        secretMetadata.set("hint", "example");
        secret.setMetadata(secretMetadata);

        when(this.secretManagerInputPort.findSecretMetadataById(this.tenant, "adminkey")).thenReturn(Mono.just(secret));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/secrets/adminkey")
                .accept(Constants.DATA_SECRET)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_SECRET)
                .expectBody().json("""
                        {
                            "created":null,
                            "description":null,
                            "metadata": {
                                "hint":"example"
                            },
                            "id":"adminkey",
                            "updated":null
                        }
                        """);
        Mockito.verify(this.secretManagerInputPort).findSecretMetadataById(this.tenant, "adminkey");
    }

    @Test
    @DisplayName("SEC-10: the value of a secret cannot be read back (?data turned off, 501 in the application): the handler is not even called")
    public void findSecretByIdAsData_json() {

        // Given
        Secret secret = new Secret();
        secret.setId("adminkey");
        secret.setData("XXXXXXX");
        Metadata secretMetadata = new Metadata();
        secretMetadata.set("hint", "example");
        secret.setMetadata(secretMetadata);

        when(this.secretManagerInputPort.findSecretById(this.tenant, "adminkey")).thenReturn(Mono.just(secret));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/secrets/adminkey?data")
                .accept(MediaType.APPLICATION_OCTET_STREAM)
                .exchange();

        // Then: FeatureDisabledException (501 through FeatureDisabledWebExceptionHandler, absent from this bench:
        // the exact status is checked by SecretValueNotReadableContextTest), never the value.
        actions
                .expectStatus().value(status -> org.assertj.core.api.Assertions.assertThat(status / 100).isNotEqualTo(2))
                .expectBody(String.class).value(body -> org.assertj.core.api.Assertions.assertThat(String.valueOf(body)).doesNotContain("XXXXXXX"));
        Mockito.verify(this.secretManagerInputPort, Mockito.never()).findSecretById(this.tenant, "adminkey");
    }

    @Test
    @DisplayName("Find an secret by id but not found, as JSON")
    public void findSecretByIdNotFound_json() {

        // Given
        when(this.secretManagerInputPort.findSecretMetadataById(this.tenant, "adminkey")).thenReturn(Mono.empty());

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/secrets/adminkey")
                .accept(Constants.DATA_SECRET)
                .exchange();

        // Then
        actions
                .expectStatus().isNotFound()
                .expectHeader().contentType(Constants.DATA_ERROR)
                .expectBody().json("""
                        {
                            "code":"SECRET_NOT_FOUND",
                            "message":"Secret adminkey doesn't exist"
                        }
                        """);
        Mockito.verify(this.secretManagerInputPort).findSecretMetadataById(this.tenant, "adminkey");
    }

    @Test
    @DisplayName("Find all secrets, as JSON")
    public void findSecrets_json() {

        // Given
        Secret secret = new Secret();
        secret.setId("adminkey");
        secret.setData("XXXXXXX");
        Metadata secretMetadata = new Metadata();
        secretMetadata.set("hint", "example");
        secret.setMetadata(secretMetadata);
        when(this.secretManagerInputPort.findSecrets(this.tenant)).thenReturn(Flux.just(secret));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/secrets")
                .accept(Constants.DATA_SECRET)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_SECRET)
                .expectBody().json("""
                        [
                            {
                                "created":null,
                                "description":null,
                                "metadata": {
                                    "hint":"example"
                                },
                                "id":"adminkey",
                                "updated":null
                            }
                        ]
                        """);
        Mockito.verify(this.secretManagerInputPort).findSecrets(this.tenant);
    }

    private String getBase() {
        return Constants.V1;
    }
}

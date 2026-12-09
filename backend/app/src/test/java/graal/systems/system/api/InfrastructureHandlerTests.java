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

import graal.systems.app.testing.TestAuthentication;
import org.springframework.context.annotation.Import;
import graal.systems.system.ApiConfiguration;
import graal.systems.system.Infrastructure;
import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockJwt;

@AutoConfigureWebTestClient
@Import(TestAuthentication.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {RestApiConfig.class, ApiConfiguration.class})
public class InfrastructureHandlerTests extends BaseHanderTests {

    @Autowired
    private WebTestClient webTestClient;

    @LocalServerPort
    private int port;

    private Tenant tenant;

    @BeforeEach
    public void before() {
        Mockito.reset(this.tenantWebArgumentResolver, this.infrastructureManagerInputPort);
        this.tenant = new Tenant();
        this.tenant.setId("my-id");
        this.tenant.setName("my-name");
        this.tenant.setDescription("my-description");
        Metadata metadata = new Metadata();
        metadata.set("secret", "nooo");
        this.tenant.setMetadata(metadata);
        Mockito.when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(tenant));
    }

    @AfterEach
    public void after() {
        Mockito.verify(this.tenantWebArgumentResolver).getTenant(Mockito.any());
        Mockito.verifyNoMoreInteractions(this.tenantWebArgumentResolver, this.infrastructureManagerInputPort);
    }

    private String getBase() {
        return Constants.V1;
    }

    @Test
    @DisplayName("Find all infrastructures, as JSON, with only public informations")
    public void findInfrastructures_json() {

        // Given
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId("my-id");
        infrastructure.setName("my-name");
        Metadata infrastructureMetadata = new Metadata();
        infrastructureMetadata.set("hint", "example");
        infrastructure.setMetadata(infrastructureMetadata);
        when(this.infrastructureManagerInputPort.findInfrastructures(this.tenant)).thenReturn(Flux.just(infrastructure));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .mutateWith(TestAuthentication.as(new InternalAuthentication(this.tenant.getId(), AuthenticationType.USER, null, jwtBuilder().issuer("http://host/realms/other").build(), null, false, "")))
                .get()
                .uri(getBase() + "/infrastructures")
                .accept(Constants.DATA_INFRASTRUCTURE)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_INFRASTRUCTURE)
                .expectBody()
                .jsonPath("$.[0].id").isEqualTo("my-id")
                .jsonPath("$.[0].name").isEqualTo("my-name")
                .jsonPath("$.[0].metadata").doesNotExist();
        Mockito.verify(this.infrastructureManagerInputPort).findInfrastructures(this.tenant);
    }

    @Test
    @DisplayName("Find all infrastructures, as JSON, with admin informations")
    public void findInfrastructures_json_admin() {

        // Given
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId("my-id");
        infrastructure.setName("my-name");
        Metadata infrastructureMetadata = new Metadata();
        infrastructureMetadata.set("hint", "example");
        infrastructure.setMetadata(infrastructureMetadata);
        when(this.infrastructureManagerInputPort.findInfrastructures(this.tenant)).thenReturn(Flux.just(infrastructure));
        // la vue Internal est celle de l'administrateur de la PLATEFORME (2026-10-03), plus de tout jeton du realm admin
        when(this.rbacService.isPlatformAdministrator()).thenReturn(reactor.core.publisher.Mono.just(true));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .mutateWith(TestAuthentication.as(new InternalAuthentication(this.tenant.getId(), AuthenticationType.USER, null, jwtBuilder().issuer("http://host/realms/admin").build(), null, false, "")))
                .get()
                .uri(getBase() + "/infrastructures")
                .accept(Constants.DATA_INFRASTRUCTURE)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_INFRASTRUCTURE)
                .expectBody()
                .jsonPath("$.[0].id").isEqualTo("my-id")
                .jsonPath("$.[0].name").isEqualTo("my-name")
                .jsonPath("$.[0].metadata").isMap()
                .jsonPath("$.[0].metadata.hint").isEqualTo("example");
        Mockito.verify(this.infrastructureManagerInputPort).findInfrastructures(this.tenant);
    }

    @Test
    @DisplayName("un jeton du realm admin qui n'est PAS l'administrateur de la plateforme (une Application) : vue Public")
    public void findInfrastructures_json_adminRealmButNotThePlatform() {
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId("my-id");
        infrastructure.setName("my-name");
        Metadata infrastructureMetadata = new Metadata();
        infrastructureMetadata.set("hint", "example");
        infrastructure.setMetadata(infrastructureMetadata);
        when(this.infrastructureManagerInputPort.findInfrastructures(this.tenant)).thenReturn(Flux.just(infrastructure));

        this.webTestClient
                .mutateWith(TestAuthentication.as(new InternalAuthentication(this.tenant.getId(), AuthenticationType.USER, null, jwtBuilder().issuer("http://host/realms/admin").build(), null, false, "")))
                .get()
                .uri(getBase() + "/infrastructures")
                .accept(Constants.DATA_INFRASTRUCTURE)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.[0].id").isEqualTo("my-id")
                .jsonPath("$.[0].metadata").doesNotExist();
        Mockito.verify(this.infrastructureManagerInputPort).findInfrastructures(this.tenant);
    }
}

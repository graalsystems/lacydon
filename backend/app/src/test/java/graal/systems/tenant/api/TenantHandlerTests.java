package graal.systems.tenant.api;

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

import graal.systems.tenant.port.TenantManagerInputPort;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static graal.systems.tenant.api.Constants.DATA_ERROR;
import static graal.systems.tenant.api.Constants.DATA_TENANT;
import static org.mockito.Mockito.when;

// S1 : en Boot 4, le bean WebTestClient ne vient plus d'un ContextCustomizer implicite ;
// il faut importer WebTestClientAutoConfiguration par @AutoConfigureWebTestClient.
@AutoConfigureWebTestClient
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {RestApiConfig.class, TestApplication.class})
public class TenantHandlerTests {

    @Autowired
    private WebTestClient webTestClient;

    @MockitoBean
    protected InstantFactory instantFactory;

    @MockitoBean
    private TenantManagerInputPort tenantManagerInputPort;

    // /tenants est l'API de la plateforme (2026-10-03) : ces cas jouent l'administrateur.
    @MockitoBean
    private graal.systems.security.rbac.RbacService rbacService;

    @BeforeEach
    public void before() {
        Mockito.reset(this.tenantManagerInputPort);
        when(this.rbacService.isPlatformAdministrator()).thenReturn(Mono.just(true));
    }

    @AfterEach
    public void after() {
        Mockito.verifyNoMoreInteractions(this.tenantManagerInputPort);
    }

    @Test
    @DisplayName("Find an tenant by name, as JSON")
    public void findTenantById_json() {

        // Given
        Tenant tenant = new Tenant();
        tenant.setId("aks-dev");
        tenant.setRealm("test");

        when(this.tenantManagerInputPort.findTenantByTenantId("aks-dev")).thenReturn(Mono.just(tenant));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/tenants/aks-dev")
                .accept(DATA_TENANT)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(DATA_TENANT)
                .expectBody().json("""
                {
                    "id":"aks-dev",
                    "realm": "test"
                }
                """);
        Mockito.verify(this.tenantManagerInputPort).findTenantByTenantId("aks-dev");
    }

    @Test
    @DisplayName("Find an tenant by name but not found, as JSON")
    public void findTenantByIdNotFound_json() {

        // Given
        when(this.tenantManagerInputPort.findTenantByTenantId("unknown")).thenReturn(Mono.empty());

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/tenants/unknown")
                .accept(DATA_TENANT)
                .exchange();

        // Then
        actions
                .expectStatus().isNotFound()
                .expectHeader().contentType(DATA_ERROR)
                .expectBody().json("""
                {
                    "code":"TENANT_NOT_FOUND",
                    "message":"Tenant unknown doesn't exist"
                }
                """);
        Mockito.verify(this.tenantManagerInputPort).findTenantByTenantId("unknown");
    }

    @Test
    @DisplayName("Find all tenants, as JSON")
    public void findTenants_json() {

        // Given
        Tenant tenant = new Tenant();
        tenant.setId("aks-dev");
        when(this.tenantManagerInputPort.findTenants()).thenReturn(Flux.just(tenant));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/tenants")
                .accept(DATA_TENANT)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(DATA_TENANT)
                .expectBody().json("""
                [
                    {
                        "id":"aks-dev"
                    }
                ]
                """);
        Mockito.verify(this.tenantManagerInputPort).findTenants();
    }

    @Test
    @DisplayName("Hors administrateur de la plateforme : la liste est refusée sans lire le registre")
    public void findTenants_refusedOutsideThePlatform() {
        when(this.rbacService.isPlatformAdministrator()).thenReturn(Mono.just(false));

        this.webTestClient
                .get()
                .uri(getBase() + "/tenants")
                .accept(DATA_TENANT)
                .exchange()
                // ce banc n'a pas le gestionnaire d'erreurs unique de l'application : le 403 est
                // prouvé par TenantsArePlatformOnlyContextTest ; ici, aucun succès
                .expectStatus().value(status -> org.assertj.core.api.Assertions.assertThat(status).isGreaterThanOrEqualTo(400));
        // verifyNoMoreInteractions (after) : le port n'a pas été appelé
    }

    private String getBase() {
        return Constants.V1;
    }
}

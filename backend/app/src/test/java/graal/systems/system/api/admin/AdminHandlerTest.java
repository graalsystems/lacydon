package graal.systems.system.api.admin;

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

import graal.systems.system.Action;
import graal.systems.system.ApiConfiguration;
import graal.systems.core.Metadata;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.port.ActionManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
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
import reactor.core.publisher.Mono;

import static graal.systems.system.api.admin.Constants.DATA_ACTION;
import static org.mockito.Mockito.when;

// S1 : en Boot 4, le bean WebTestClient ne vient plus d'un ContextCustomizer implicite ;
// il faut importer WebTestClientAutoConfiguration par @AutoConfigureWebTestClient.
@AutoConfigureWebTestClient
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {AdminRestApiConfig.class, ApiConfiguration.class})
public class AdminHandlerTest {

    @Autowired
    private WebTestClient webTestClient;

    @MockitoBean
    protected InstantFactory instantFactory;

    @MockitoBean
    private ActionManagerInputPort actionManagerInputPort;

    @MockitoBean
    private TenantManagerInputPort tenantManagerInputPort;

    @MockitoBean
    private graal.systems.security.rbac.RbacService rbacService;

    @BeforeEach
    public void before() {
        Mockito.reset(this.actionManagerInputPort);
        when(this.rbacService.isPlatformAdministrator()).thenReturn(Mono.just(true));
    }

    /**
     * Revue sécurité du 2026-11-25 : {@code POST /actions} est réservé à l'administrateur de la plateforme. Hors de lui,
     * l'action n'est jamais exécutée (le {@code verifyNoMoreInteractions} du {@code @AfterEach} le prouve) ; le 403
     * lui-même est rendu par le gestionnaire d'erreurs de l'application, absent de cette tranche :
     * {@code ActionsArePlatformOnlyContextTest} le mesure dans le vrai contexte.
     */
    @Test
    @DisplayName("POST /actions par un appelant qui n'est pas administrateur de la plateforme : aucune action exécutée")
    public void anActionIsNeverExecutedForAnyoneButThePlatformAdministrator() {
        when(this.rbacService.isPlatformAdministrator()).thenReturn(Mono.just(false));

        this.webTestClient
                .post()
                .uri(getBase() + "/actions")
                .contentType(DATA_ACTION)
                .accept(DATA_ACTION)
                .bodyValue("""
                        {
                            "type": "clean-tenant",
                            "metadata":{"tenant":"autre-locataire"}
                        }
                        """)
                .exchange()
                .expectStatus().value(status -> org.assertj.core.api.Assertions.assertThat(status).isNotEqualTo(201));
    }

    @AfterEach
    public void after() {
        Mockito.verifyNoMoreInteractions(this.actionManagerInputPort);
    }

    @Test
    @DisplayName("Create a new action")
    public void createAction() {

        // Given
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");

        Action action = new Action();
        action.setType("clean");
        action.setMetadata(metadata);

        when(this.actionManagerInputPort.execute(action)).thenReturn(Mono.just(action));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .post()
                .uri(getBase() + "/actions")
                .contentType(DATA_ACTION)
                .accept(DATA_ACTION)
                .bodyValue("""
                        {
                            "type": "clean",
                            "metadata":{"key1":"value1"}
                        }
                        """
                )
                .exchange();

        // Then
        actions
                .expectStatus().isCreated()
                .expectHeader().contentType(DATA_ACTION)
                .expectBody().json("""
                {
                    "type": "clean",
                    "metadata":{"key1":"value1"}
                }
                """);
        Mockito.verify(this.actionManagerInputPort).execute(action);
    }

    private String getBase() {
        return Constants.V1;
    }
}

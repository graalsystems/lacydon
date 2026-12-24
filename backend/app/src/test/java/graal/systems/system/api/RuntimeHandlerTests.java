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
import graal.systems.core.Metadata;
import graal.systems.system.Runtime;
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
public class RuntimeHandlerTests extends BaseHanderTests {

    @Autowired
    private WebTestClient webTestClient;

    @LocalServerPort
    private int port;

    private Tenant tenant;

    @BeforeEach
    public void before() {
        Mockito.reset(this.tenantWebArgumentResolver, this.runtimeManagerInputPort);
        this.tenant = new Tenant();
        Mockito.when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(tenant));
    }

    @AfterEach
    public void after() {
        Mockito.verify(this.tenantWebArgumentResolver).getTenant(Mockito.any());
        Mockito.verifyNoMoreInteractions(this.tenantWebArgumentResolver, this.runtimeManagerInputPort);
    }

    @Test
    @DisplayName("Find an runtime by id, as JSON")
    public void findRuntimeById_json() {

        // Given
        Runtime runtime = new Runtime();
        runtime.setId("run1");
        runtime.setName("XXXXXXX");
        Metadata runtimeMetadata = new Metadata();
        runtimeMetadata.set("hint", "example");
        runtime.setMetadata(runtimeMetadata);

        when(this.runtimeManagerInputPort.findRuntimeById(this.tenant, "run1")).thenReturn(Mono.just(runtime));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/runtimes/run1")
                .accept(Constants.DATA_RUNTIME)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_RUNTIME)
                .expectBody().json("""
                {
                    "created":null,
                    "description":null,
                    "metadata": {
                        "hint":"example"
                    },
                    "id":"run1",
                    "name":"XXXXXXX",
                    "updated":null
                }
                """);
        Mockito.verify(this.runtimeManagerInputPort).findRuntimeById(this.tenant, "run1");
    }

    @Test
    @DisplayName("Find an runtime by id but not found, as JSON")
    public void findRuntimeByIdNotFound_json() {

        // Given
        when(this.runtimeManagerInputPort.findRuntimeById(this.tenant, "unknown")).thenReturn(Mono.empty());

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/runtimes/unknown")
                .accept(Constants.DATA_RUNTIME)
                .exchange();

        // Then
        actions
                .expectStatus().isNotFound()
                .expectHeader().contentType(Constants.DATA_ERROR)
                .expectBody().json("""
                {
                    "code":"RUNTIME_NOT_FOUND",
                    "message":"Runtime unknown doesn't exist"
                }
                """);
        Mockito.verify(this.runtimeManagerInputPort).findRuntimeById(this.tenant, "unknown");
    }

    @Test
    @DisplayName("Find all runtimes, as JSON")
    public void findRuntimes_json() {

        // Given
        Runtime runtime = new Runtime();
        runtime.setId("run1");
        runtime.setName("XXXXXXX");
        Metadata runtimeMetadata = new Metadata();
        runtimeMetadata.set("hint", "example");
        runtime.setMetadata(runtimeMetadata);
        when(this.runtimeManagerInputPort.findRuntimes(this.tenant)).thenReturn(Flux.just(runtime));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/runtimes")
                .accept(Constants.DATA_RUNTIME)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_RUNTIME)
                .expectBody().json("""
                [
                    {
                        "created":null,
                        "description":null,
                        "metadata": {
                            "hint":"example"
                        },
                        "id":"run1",
                        "name":"XXXXXXX",
                        "updated":null
                    }
                ]
                """);
        Mockito.verify(this.runtimeManagerInputPort).findRuntimes(this.tenant);
    }

    private String getBase() {
        return Constants.V1;
    }
}

package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Tenant;
import graal.systems.system.ApiConfiguration;
import graal.systems.system.Workspace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

import static org.mockito.Mockito.when;

/**
 * Debt 58 (2026-10-06): starting and stopping a workspace through the API — 202, explicit 404, 403 without
 * permission.
 */
@AutoConfigureWebTestClient
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {RestApiConfig.class, ApiConfiguration.class})
public class WorkspaceHandlerTests extends BaseHanderTests {

    @Autowired
    private WebTestClient webTestClient;

    private Tenant tenant;

    @BeforeEach
    public void before() {
        Mockito.reset(this.workspaceManagerInputPort, this.tenantWebArgumentResolver);
        this.tenant = new Tenant();
        when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(this.tenant));
    }

    @AfterEach
    public void after() {
        Mockito.verifyNoMoreInteractions(this.workspaceManagerInputPort);
    }

    @Test
    @DisplayName("POST /workspaces/{id}/start and /stop: 202 without a body when the handler has acted")
    void startAndStopAreAccepted() {
        Workspace workspace = new Workspace();
        workspace.setId("ws1");
        when(this.workspaceManagerInputPort.startWorkspace(this.tenant, "ws1")).thenReturn(Mono.just(workspace));
        when(this.workspaceManagerInputPort.stopWorkspace(this.tenant, "ws1")).thenReturn(Mono.just(workspace));

        this.webTestClient.post().uri(Constants.V1 + "/workspaces/ws1/start").exchange().expectStatus().isAccepted().expectBody().isEmpty();
        this.webTestClient.post().uri(Constants.V1 + "/workspaces/ws1/stop").exchange().expectStatus().isAccepted().expectBody().isEmpty();
        Mockito.verify(this.workspaceManagerInputPort).startWorkspace(this.tenant, "ws1");
        Mockito.verify(this.workspaceManagerInputPort).stopWorkspace(this.tenant, "ws1");
    }

    @Test
    @DisplayName("unknown workspace: 404 WORKSPACE_NOT_FOUND; permission refused: 403 UNAUTHORIZED")
    void unknownIsNotFoundAndRefusalIsForbidden() {
        when(this.workspaceManagerInputPort.stopWorkspace(this.tenant, "unknown")).thenReturn(Mono.empty());
        when(this.workspaceManagerInputPort.startWorkspace(this.tenant, "ws1"))
                .thenReturn(Mono.error(SharedErrorCodes.UNAUTHORIZED.wrapAsException("/workspace/edit")));

        this.webTestClient.post().uri(Constants.V1 + "/workspaces/unknown/stop").exchange()
                .expectStatus().isNotFound().expectBody().jsonPath("$.code").isEqualTo("WORKSPACE_NOT_FOUND");
        this.webTestClient.post().uri(Constants.V1 + "/workspaces/ws1/start").header("Authorization", "Bearer x").exchange()
                .expectStatus().isForbidden().expectBody().jsonPath("$.code").isEqualTo("UNAUTHORIZED");
        Mockito.verify(this.workspaceManagerInputPort).stopWorkspace(this.tenant, "unknown");
        Mockito.verify(this.workspaceManagerInputPort).startWorkspace(this.tenant, "ws1");
    }
}

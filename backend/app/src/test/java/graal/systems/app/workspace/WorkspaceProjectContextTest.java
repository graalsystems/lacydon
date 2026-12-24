package graal.systems.app.workspace;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Debts 41 and 58 on the <strong>real</strong> context (2026-10-06): a workspace attached to a project
 * can be opened by whoever modifies the project (Project Owner), not by whoever only reads it (Project Reader);
 * starting and stopping a workspace are operations of the contract, refused without permission and to another
 * tenant; a workspace cannot be attached to another tenant's project.
 */
class WorkspaceProjectContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String WS = "c41-ws-project";
    static final String WS_FREE = "c41-ws-libre";
    static final MediaType WORKSPACE = MediaType.parseMediaType("application/vnd.graal.systems.v1.workspace+json");

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql(
                "insert into s_system.workspace(id, tenant_id, created, name, description, owner, type, version, updated, infrastructure_id, instance_type, metadata, project_id) values "
                        + "('" + WS + "', '" + TENANT_A + "', now(), 'code', 'c41', 'c7-user-a', 'vscode', '1', now(), 'c41-infra', 'Standard_General_G4_v1', '{}', 'c7-project-a'), "
                        + "('" + WS_FREE + "', '" + TENANT_A + "', now(), 'libre', 'c41', 'c7-user-a', 'vscode', '1', now(), 'c41-infra', 'Standard_General_G4_v1', '{}', null) "
                        + "on conflict do nothing",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('c41-po', '" + TENANT_A + "', 'sub-c41-po', 'c41-paul', '***************', 'c41-paul@graal.test', false, now(), now()), "
                        + "('c41-pr', '" + TENANT_A + "', 'sub-c41-pr', 'c41-rita', '***************', 'c41-rita@graal.test', false, now(), now()) "
                        + "on conflict do nothing",
                // Project Owner (/project/*) and Project Reader (/project/read) on A's project, no permission on workspaces.
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('c41-ra-po', '" + TENANT_A + "', '0000-0000-0000-0004', 'c41-po', 'user', 'c7-project-a', 'project', now(), now()), "
                        + "('c41-ra-pr', '" + TENANT_A + "', '0000-0000-0000-0007', 'c41-pr', 'user', 'c7-project-a', 'project', now(), now()) "
                        + "on conflict do nothing");
    }

    private EntityExchangeResult<String> post(String path, String token, String tenant) {
        return this.client.post().uri(path).accept(MediaType.ALL)
                .header("Authorization", "Bearer " + token).header("X-Tenant", tenant)
                .exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("Project Owner: opens the workspace attached to THEIR project (201), not a workspace without a project")
    void theProjectEditorOpensTheAttachedWorkspace() {
        String paul = FullContext.userToken(FullContext.REALM_A, "sub-c41-po");
        EntityExchangeResult<String> attached = post("/api/w/" + WS + "/_session", paul, TENANT_A);
        assertThat(attached.getStatus().value()).as("reponse: %s", attached.getResponseBody()).isEqualTo(201);
        assertThat(attached.getResponseBody()).contains("https://" + WS + ".ws.graal.test/_graal/open?ticket=");

        EntityExchangeResult<String> free = post("/api/w/" + WS_FREE + "/_session", paul, TENANT_A);
        assertThat(free.getStatus().is4xxClientError()).as("reponse: %s", free.getResponseBody()).isTrue();
        assertThat(free.getResponseHeaders().get(HttpHeaders.SET_COOKIE)).isNull();
    }

    @Test
    @DisplayName("Project Reader: reading the project does not open the workspace — opening it means running code there")
    void theProjectReaderCannotOpen() {
        EntityExchangeResult<String> result = post("/api/w/" + WS + "/_session", FullContext.userToken(FullContext.REALM_A, "sub-c41-pr"), TENANT_A);
        assertThat(result.getStatus().is4xxClientError()).as("reponse: %s", result.getResponseBody()).isTrue();
        assertThat(result.getResponseHeaders().get(HttpHeaders.SET_COOKIE)).isNull();
    }

    @Test
    @DisplayName("another tenant: neither open, nor start, nor stop — through its own tenant as when posing as A")
    void anotherTenantIsRefused() {
        String bob = FullContext.userToken(FullContext.REALM_B, "sub-b");
        for (String tenant : new String[]{FullContext.TENANT_B, TENANT_A}) {
            assertThat(post("/api/w/" + WS + "/_session", bob, tenant).getStatus().is4xxClientError()).isTrue();
            assertThat(post("/api/v1/workspaces/" + WS + "/start", bob, tenant).getStatus().is4xxClientError()).isTrue();
            assertThat(post("/api/v1/workspaces/" + WS + "/stop", bob, tenant).getStatus().is4xxClientError()).isTrue();
        }
    }

    @Test
    @DisplayName("start / stop: 403 without the permission; the Tenant Administrator passes (missing infrastructure: explicit 400); 404 for an unknown workspace")
    void startAndStopAreGuarded() {
        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        assertThat(post("/api/v1/workspaces/" + WS + "/start", carole, TENANT_A).getStatus().value()).isEqualTo(403);
        assertThat(post("/api/v1/workspaces/" + WS + "/stop", carole, TENANT_A).getStatus().value()).isEqualTo(403);
        assertThat(post("/api/v1/workspaces/" + WS + "/stop", FullContext.userToken(FullContext.REALM_A, "sub-c41-pr"), TENANT_A).getStatus().value())
                .as("Project Reader").isEqualTo(403);

        // The Tenant Administrator passes the permission; the workspace's infrastructure does not exist in the harness:
        // nothing is started, and it is said (400 INFRASTRUCTURE_NOT_FOUND), never a silent 202.
        String alice = FullContext.userToken(FullContext.REALM_A, "sub-a");
        EntityExchangeResult<String> started = post("/api/v1/workspaces/" + WS + "/start", alice, TENANT_A);
        assertThat(started.getStatus().value()).as("reponse: %s", started.getResponseBody()).isEqualTo(400);
        assertThat(started.getResponseBody()).contains("INFRASTRUCTURE_NOT_FOUND");
        assertThat(post("/api/v1/workspaces/" + WS + "/stop", alice, TENANT_A).getResponseBody()).contains("INFRASTRUCTURE_NOT_FOUND");
        EntityExchangeResult<String> unknown = post("/api/v1/workspaces/c41-unknown/stop", alice, TENANT_A);
        assertThat(unknown.getStatus().value()).isEqualTo(404);
        assertThat(unknown.getResponseBody()).contains("WORKSPACE_NOT_FOUND");
    }

    @Test
    @DisplayName("creating a workspace attached to the project of ANOTHER tenant: 400 PROJECT_NOT_FOUND, nothing written")
    void aWorkspaceCannotBeAttachedToAForeignProject() {
        EntityExchangeResult<String> result = this.client.post().uri("/api/v1/workspaces").accept(WORKSPACE).contentType(WORKSPACE)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a")).header("X-Tenant", TENANT_A)
                .bodyValue("{\"name\":\"c41-etranger\",\"type\":\"vscode\",\"infrastructure_id\":\"c41-infra\","
                        + "\"instance_type\":\"Standard_General_G4_v1\",\"project_id\":\"c7-project-b\"}")
                .exchange().expectBody(String.class).returnResult();
        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("PROJECT_NOT_FOUND");
        assertThat(FullContext.queryString("select count(*) from s_system.workspace where name = 'c41-etranger'")).isEqualTo("0");
    }
}

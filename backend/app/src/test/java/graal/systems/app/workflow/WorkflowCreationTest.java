package graal.systems.app.workflow;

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
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The creation of a workflow ({@code POST /projects/{id}/workflows}) on the <strong>real</strong>
 * context: the mandatory identity, and the owner of a workflow created by a machine token.
 *
 * <ul>
 *   <li>Without {@code identity_id}: 400 {@code MISSING_PARAMETER}, not a 500 at bind (the column
 *       is NOT NULL).</li>
 *   <li>CLIENT token (decision of 2026-10-01): the contract carries no {@code owner}, the server
 *       forces it to the caller ({@code azp}); a supplied owner that is not them → 400
 *       {@code INVALID_OWNER}, as for jobs ({@code JobManager#checkClientOwner}).</li>
 * </ul>
 */
class WorkflowCreationTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String REALM_A = FullContext.REALM_A;
    static final String PROJECT_A = "c7-project-a";

    /** A Tenant Administrator client of tenant A, specific to this test. */
    static final String AGENT = "wf-agent-createur";

    static final MediaType WORKFLOW = MediaType.parseMediaType("application/vnd.graal.systems.v1.workflow+json");

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('wf-ra-agent', '" + TENANT_A + "', '0000-0000-0000-0001', '" + AGENT + "', 'client', '" + TENANT_A + "', 'tenant', now(), now()) "
                + "on conflict do nothing");
    }

    @Test
    @DisplayName("without identity_id: 400 MISSING_PARAMETER, and no row")
    void anIdentityIsRequired() {
        Map<String, Object> body = body("wf-without-identity");
        body.remove("identity_id");
        EntityExchangeResult<String> result = post(FullContext.userToken(REALM_A, "sub-a"), body);
        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("MISSING_PARAMETER").contains("identity_id");
        assertThat(count("wf-without-identity")).isEqualTo("0");
    }

    @Test
    @DisplayName("a user creates a workflow: 201, they are its owner")
    void aUserOwnsTheWorkflow() {
        EntityExchangeResult<String> result = post(FullContext.userToken(REALM_A, "sub-a"), body("wf-user"));
        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isEqualTo(201);
        assertThat(owner("wf-user")).isEqualTo("c7-user-a");
    }

    @Test
    @DisplayName("a machine token creates a workflow: 201, owner forced to its azp")
    void aClientOwnsTheWorkflow() {
        EntityExchangeResult<String> result = post(FullContext.clientToken(REALM_A, AGENT), body("wf-agent"));
        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isEqualTo(201);
        assertThat(owner("wf-agent")).isEqualTo(AGENT);
    }

    @Test
    @DisplayName("a machine token naming another owner: 400 INVALID_OWNER, and no row")
    void aClientCannotNameAnotherOwner() {
        Map<String, Object> body = body("wf-agent-forged");
        body.put("owner", "c7-user-a");
        EntityExchangeResult<String> result = post(FullContext.clientToken(REALM_A, AGENT), body);
        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("INVALID_OWNER");
        assertThat(count("wf-agent-forged")).isEqualTo("0");
    }

    private EntityExchangeResult<String> post(String token, Map<String, Object> body) {
        return this.client.post().uri("/api/v1/projects/" + PROJECT_A + "/workflows")
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant", TENANT_A)
                .contentType(WORKFLOW)
                .accept(MediaType.ALL)
                .bodyValue(body)
                .exchange()
                .expectBody(String.class)
                .returnResult();
    }

    private static Map<String, Object> body(String name) {
        Map<String, Object> body = new HashMap<>();
        body.put("name", name);
        body.put("description", "creation");
        body.put("identity_id", FullContext.IDENTITY_A);
        body.put("tasks", List.of());
        return body;
    }

    private static String count(String name) {
        return FullContext.queryString("select count(*) from s_system.workflow where name = '" + name + "'");
    }

    private static String owner(String name) {
        return FullContext.queryString("select owner from s_system.workflow where name = '" + name + "'");
    }
}

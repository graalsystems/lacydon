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
 * La creation d'un workflow ({@code POST /projects/{id}/workflows}) sur le <strong>vrai</strong>
 * contexte : l'identite obligatoire, et le proprietaire d'un workflow cree par un jeton machine.
 *
 * <ul>
 *   <li>Sans {@code identity_id} : 400 {@code MISSING_PARAMETER}, pas un 500 au bind (la colonne
 *       est NOT NULL).</li>
 *   <li>Jeton CLIENT (decision du 2026-10-01) : le contrat ne porte pas d'{@code owner}, le serveur
 *       l'impose a l'appelant ({@code azp}) ; un owner fourni qui n'est pas lui → 400
 *       {@code INVALID_OWNER}, comme pour les jobs ({@code JobManager#checkClientOwner}).</li>
 * </ul>
 */
class WorkflowCreationTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String REALM_A = FullContext.REALM_A;
    static final String PROJECT_A = "c7-projet-a";

    /** Un client Tenant Administrator du locataire A, propre a ce test. */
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
    @DisplayName("sans identity_id : 400 MISSING_PARAMETER, et aucune ligne")
    void anIdentityIsRequired() {
        Map<String, Object> body = body("wf-sans-identite");
        body.remove("identity_id");
        EntityExchangeResult<String> result = post(FullContext.userToken(REALM_A, "sub-a"), body);
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("MISSING_PARAMETER").contains("identity_id");
        assertThat(count("wf-sans-identite")).isEqualTo("0");
    }

    @Test
    @DisplayName("un utilisateur cree un workflow : 201, il en est le proprietaire")
    void aUserOwnsTheWorkflow() {
        EntityExchangeResult<String> result = post(FullContext.userToken(REALM_A, "sub-a"), body("wf-utilisateur"));
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(201);
        assertThat(owner("wf-utilisateur")).isEqualTo("c7-user-a");
    }

    @Test
    @DisplayName("un jeton machine cree un workflow : 201, owner impose a son azp")
    void aClientOwnsTheWorkflow() {
        EntityExchangeResult<String> result = post(FullContext.clientToken(REALM_A, AGENT), body("wf-agent"));
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(201);
        assertThat(owner("wf-agent")).isEqualTo(AGENT);
    }

    @Test
    @DisplayName("un jeton machine qui nomme un autre proprietaire : 400 INVALID_OWNER, et aucune ligne")
    void aClientCannotNameAnotherOwner() {
        Map<String, Object> body = body("wf-agent-usurpe");
        body.put("owner", "c7-user-a");
        EntityExchangeResult<String> result = post(FullContext.clientToken(REALM_A, AGENT), body);
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("INVALID_OWNER");
        assertThat(count("wf-agent-usurpe")).isEqualTo("0");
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

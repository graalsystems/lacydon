// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.context;

import graal.systems.core.Application;
import graal.systems.iam.adapter.RemoteApplicationRegistryAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;

/**
 * G3 (proposal of 12/11, contract E1 "service MCP"): an Application — a third party's {@code client_credentials}
 * machine account, for example an MCP client — is limited to ONE project, and this is proven WITHOUT
 * {@code graal-seed} or any {@code platform-admin} token. Everything goes through the public API, under the
 * token of a Tenant Administrator of its tenant (alice):
 * <ol>
 *   <li>{@code POST /applications}: the Application is born without any permission (it does not inherit from
 *   its creator);</li> <li>{@code POST /assignments}: Project Contributor on project A, and nothing else;</li>
 *   <li>{@code POST /agent-policies}: {@code allowed_projects = [A]}, without {@code approval_operations}.</li>
 * </ol>
 * Then, under the Application's token ({@code azp} = its id, the {@code client_id} of its Keycloak client): it
 * reads and writes A, receives 403 on B (from RBAC alone, then from the policy), gives itself no permission,
 * and — without {@code approval_operations} — is never put on hold for an approval (no 202).
 *
 * <p>The harness has no Keycloak administration: the remote registry of Applications is replaced by a
 * double that returns the created client (what {@code KeycloakRemoteApplicationRegistryAdapter} does: {@code
 * clientId} = the Application id, service account, secret). The {@code client_credentials} token that Keycloak
 * would issue is forged by {@link FullContext#clientToken} and signed by the harness JWKS, like every token of
 * the context tests.</p>
 */
class ApplicationLimitedToAProjectContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final MediaType APPLICATION = MediaType.parseMediaType("application/vnd.graal.systems.v1.application+json");
    static final MediaType ASSIGNMENT = MediaType.parseMediaType("application/vnd.graal.systems.v1.assignment+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");
    static final String PROJECT_CONTRIBUTOR = "0000-0000-0000-0005";

    @MockitoBean
    RemoteApplicationRegistryAdapter keycloak;

    private final ObjectMapper json = new ObjectMapper();
    private final String projectA = "g3-project-a-" + UUID.randomUUID();
    private final String projectB = "g3-project-b-" + UUID.randomUUID();
    private String application;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        Mockito.when(this.keycloak.createApplication(any(), any())).thenAnswer(inv -> {
            Application created = inv.getArgument(1);
            created.setRemoteApplicationId("kc-" + created.getId());
            created.setRemoteApplicationSecret("keycloak-double-secret");
            return Mono.just(created);
        });
        Mockito.when(this.keycloak.deleteApplication(any(), any())).thenReturn(Mono.empty());
        FullContext.sql("insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                + "('" + this.projectA + "', '" + TENANT_A + "', 'Project A', 'before', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a'), "
                + "('" + this.projectB + "', '" + TENANT_A + "', 'Project B', 'untouched', 'user', now(), now(), false, false, '#0b0b0b', 'c7-user-a')");
    }

    @AfterEach
    void forget() {
        if (this.application != null) {
            FullContext.sql(
                    "delete from s_ai.agent_policy where principal_id = '" + this.application + "'",
                    "delete from s_iam.role_assignment where principal_id = '" + this.application + "' or resource_id = '" + this.application + "'",
                    "delete from s_iam.application where id = '" + this.application + "'");
        }
        FullContext.sql("delete from s_iam.role_assignment where resource_id in ('" + this.projectA + "', '" + this.projectB + "')",
                "delete from s_system.project where id in ('" + this.projectA + "', '" + this.projectB + "')");
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private String machine() {
        return FullContext.clientToken(FullContext.REALM_A, this.application);
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, String token, MediaType type, String body) {
        WebTestClient.RequestBodySpec spec = this.client.method(method).uri(uri).accept(MediaType.ALL)
                .header("Authorization", "Bearer " + token).header("X-Tenant", TENANT_A);
        if (body != null) {
            return spec.contentType(type).bodyValue(body).exchange().expectBody(String.class).returnResult();
        }
        return spec.exchange().expectBody(String.class).returnResult();
    }

    private JsonNode body(EntityExchangeResult<String> r) {
        return this.json.readTree(r.getResponseBody() == null ? "{}" : r.getResponseBody());
    }

    private String json(Object value) {
        return this.json.writeValueAsString(value);
    }

    private String description(String project) {
        return FullContext.queryString("select description from s_system.project where id = '" + project + "'");
    }

    @Test
    @DisplayName("G3: an Application created by a Tenant Administrator, limited to project A, reads and writes A, gets 403 on B, without approval by default")
    void anApplicationLimitedToOneProject() {
        // 1. The Application, through the public API, under the token of a Tenant Administrator (no platform-admin).
        EntityExchangeResult<String> created = call(HttpMethod.POST, "/api/v1/applications", alice(), APPLICATION,
                json(Map.of("name", "client MCP thirdparty", "description", "G3")));
        assertThat(created.getStatus().value()).as("response: %s", created.getResponseBody()).isEqualTo(201);
        this.application = body(created).path("id").asText();
        assertThat(this.application).isNotBlank();

        // It is born without any permission: neither A nor B.
        assertThat(call(HttpMethod.GET, "/api/v1/projects/" + this.projectA, machine(), null, null).getStatus().value())
                .as("no permission inherited from its creator").isIn(403, 404);

        // 2. A role on A only.
        EntityExchangeResult<String> assigned = call(HttpMethod.POST, "/api/v1/assignments", alice(), ASSIGNMENT, json(Map.of(
                "role_id", PROJECT_CONTRIBUTOR, "principal_type", "client", "principal_id", this.application,
                "resource_type", "project", "resource_id", this.projectA)));
        assertThat(assigned.getStatus().value()).as("response: %s", assigned.getResponseBody()).isEqualTo(201);

        assertThat(call(HttpMethod.GET, "/api/v1/projects/" + this.projectA, machine(), null, null).getStatus().value())
                .as("A, through its role").isEqualTo(200);
        EntityExchangeResult<String> rbacOnB = call(HttpMethod.GET, "/api/v1/projects/" + this.projectB, machine(), null, null);
        assertThat(rbacOnB.getStatus().value()).as("B, through RBAC alone: %s", rbacOnB.getResponseBody()).isEqualTo(403);

        // 3. Its agent policy: project A, and NO operation subject to approval (the default).
        EntityExchangeResult<String> policy = call(HttpMethod.POST, "/api/v1/agent-policies", alice(), MediaType.APPLICATION_JSON,
                json(Map.of("principal_id", this.application, "name", "third-party MCP client on A", "allowed_projects", List.of(this.projectA))));
        assertThat(policy.getStatus().value()).as("response: %s", policy.getResponseBody()).isEqualTo(201);
        JsonNode approvals = body(policy).path("approval_operations");
        assertThat(approvals.isMissingNode() || approvals.isNull() || approvals.isEmpty())
                .as("no approval_operations by default: %s", policy.getResponseBody()).isTrue();
        assertThat(body(policy).path("allowed_projects").toString()).isEqualTo("[\"" + this.projectA + "\"]");
        assertThat(body(policy).path("created_by").asText()).as("set by alice, not by the platform").isEqualTo("c7-user-a");

        // Read: A yes, B no (the policy refuses before RBAC, naming it).
        EntityExchangeResult<String> readA = call(HttpMethod.GET, "/api/v1/projects/" + this.projectA, machine(), null, null);
        assertThat(readA.getStatus().value()).as("response: %s", readA.getResponseBody()).isEqualTo(200);
        EntityExchangeResult<String> readB = call(HttpMethod.GET, "/api/v1/projects/" + this.projectB, machine(), null, null);
        assertThat(readB.getStatus().value()).as("response: %s", readB.getResponseBody()).isEqualTo(403);
        assertThat(readB.getResponseBody()).contains("AGENT_PROJECT_NOT_ALLOWED");

        // Write: A passes DIRECTLY (200, never 202: no approval_operations); B is refused, nothing is written.
        String patch = "[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"par l'Application\"}]";
        EntityExchangeResult<String> writeA = call(HttpMethod.PATCH, "/api/v1/projects/" + this.projectA, machine(), PATCH, patch);
        assertThat(writeA.getStatus().value()).as("response: %s", writeA.getResponseBody()).isEqualTo(200);
        assertThat(description(this.projectA)).isEqualTo("par l'Application");
        EntityExchangeResult<String> writeB = call(HttpMethod.PATCH, "/api/v1/projects/" + this.projectB, machine(), PATCH, patch);
        assertThat(writeB.getStatus().value()).as("response: %s", writeB.getResponseBody()).isEqualTo(403);
        assertThat(description(this.projectB)).isEqualTo("untouched");

        // It gives itself no permission: no assignment, no policy, no new Application.
        assertThat(call(HttpMethod.POST, "/api/v1/assignments", machine(), ASSIGNMENT, json(Map.of(
                "role_id", PROJECT_CONTRIBUTOR, "principal_type", "client", "principal_id", this.application,
                "resource_type", "project", "resource_id", this.projectB))).getStatus().value())
                .as("s'affecter B").isEqualTo(403);
        assertThat(call(HttpMethod.POST, "/api/v1/agent-policies", machine(), MediaType.APPLICATION_JSON,
                json(Map.of("principal_id", this.application, "allowed_projects", List.of(this.projectB)))).getStatus().value())
                .as("widen its policy").isEqualTo(403);
        assertThat(call(HttpMethod.POST, "/api/v1/applications", machine(), APPLICATION,
                json(Map.of("name", "another one", "description", "G3"))).getStatus().value())
                .as("create another Application").isEqualTo(403);
        assertThat(FullContext.queryString("select count(*) from s_iam.role_assignment where principal_id = '" + this.application
                + "' and resource_id = '" + this.projectB + "'")).isEqualTo("0");

        // The list of projects it sees: A, not B.
        EntityExchangeResult<String> list = call(HttpMethod.GET, "/api/v1/projects", machine(), null, null);
        assertThat(list.getStatus().value()).as("response: %s", list.getResponseBody()).isEqualTo(200);
        assertThat(list.getResponseBody()).contains(this.projectA).doesNotContain(this.projectB);
    }
}

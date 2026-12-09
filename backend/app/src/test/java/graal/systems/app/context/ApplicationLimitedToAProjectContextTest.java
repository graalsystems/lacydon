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
 * G3 (proposition du 12/11, contrat E1 « MCP de service ») : une Application — compte machine
 * {@code client_credentials} d'un tiers, par exemple un client MCP — se limite à UN projet, et cela se prouve SANS
 * {@code graal-seed} ni aucun jeton {@code platform-admin}. Tout passe par l'API publique, sous le jeton d'une
 * Tenant Administrator de son locataire (alice) :
 * <ol>
 *   <li>{@code POST /applications} : l'Application naît sans aucun droit (elle n'hérite pas de sa créatrice) ;</li>
 *   <li>{@code POST /assignments} : Project Contributor sur le projet A, et rien d'autre ;</li>
 *   <li>{@code POST /agent-policies} : {@code allowed_projects = [A]}, sans {@code approval_operations}.</li>
 * </ol>
 * Puis, sous le jeton de l'Application ({@code azp} = son id, le {@code client_id} de son client Keycloak) : elle lit et
 * écrit A, reçoit 403 sur B (par le RBAC seul, puis par la politique), ne se donne aucun droit, et — sans
 * {@code approval_operations} — n'est jamais mise en attente d'une validation (aucun 202).
 *
 * <p>Le harnais n'a pas d'administration Keycloak : le registre distant des Applications est remplacé par un
 * double qui rend le client créé (ce que fait {@code KeycloakRemoteApplicationRegistryAdapter} : {@code clientId} =
 * l'id de l'Application, compte de service, secret). Le jeton {@code client_credentials} que Keycloak émettrait est
 * fabriqué par {@link FullContext#clientToken} et signé par le JWKS du harnais, comme tout jeton des tests de
 * contexte.</p>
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
    private final String projectA = "g3-projet-a-" + UUID.randomUUID();
    private final String projectB = "g3-projet-b-" + UUID.randomUUID();
    private String application;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        Mockito.when(this.keycloak.createApplication(any(), any())).thenAnswer(inv -> {
            Application created = inv.getArgument(1);
            created.setRemoteApplicationId("kc-" + created.getId());
            created.setRemoteApplicationSecret("secret-du-double-keycloak");
            return Mono.just(created);
        });
        Mockito.when(this.keycloak.deleteApplication(any(), any())).thenReturn(Mono.empty());
        FullContext.sql("insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                + "('" + this.projectA + "', '" + TENANT_A + "', 'Projet A', 'avant', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a'), "
                + "('" + this.projectB + "', '" + TENANT_A + "', 'Projet B', 'intouché', 'user', now(), now(), false, false, '#0b0b0b', 'c7-user-a')");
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
    @DisplayName("G3 : une Application créée par une Tenant Administrator, limitée au projet A, lit et écrit A, reçoit 403 sur B, sans validation par défaut")
    void anApplicationLimitedToOneProject() {
        // 1. L'Application, par l'API publique, sous le jeton d'une Tenant Administrator (pas de platform-admin).
        EntityExchangeResult<String> created = call(HttpMethod.POST, "/api/v1/applications", alice(), APPLICATION,
                json(Map.of("name", "client MCP tiers", "description", "G3")));
        assertThat(created.getStatus().value()).as("réponse : %s", created.getResponseBody()).isEqualTo(201);
        this.application = body(created).path("id").asText();
        assertThat(this.application).isNotBlank();

        // Elle naît sans aucun droit : ni A, ni B.
        assertThat(call(HttpMethod.GET, "/api/v1/projects/" + this.projectA, machine(), null, null).getStatus().value())
                .as("aucun droit hérité de sa créatrice").isIn(403, 404);

        // 2. Un rôle sur A seulement.
        EntityExchangeResult<String> assigned = call(HttpMethod.POST, "/api/v1/assignments", alice(), ASSIGNMENT, json(Map.of(
                "role_id", PROJECT_CONTRIBUTOR, "principal_type", "client", "principal_id", this.application,
                "resource_type", "project", "resource_id", this.projectA)));
        assertThat(assigned.getStatus().value()).as("réponse : %s", assigned.getResponseBody()).isEqualTo(201);

        assertThat(call(HttpMethod.GET, "/api/v1/projects/" + this.projectA, machine(), null, null).getStatus().value())
                .as("A, par son rôle").isEqualTo(200);
        EntityExchangeResult<String> rbacOnB = call(HttpMethod.GET, "/api/v1/projects/" + this.projectB, machine(), null, null);
        assertThat(rbacOnB.getStatus().value()).as("B, par le RBAC seul : %s", rbacOnB.getResponseBody()).isEqualTo(403);

        // 3. Sa politique d'agent : le projet A, et AUCUNE opération soumise à validation (le défaut).
        EntityExchangeResult<String> policy = call(HttpMethod.POST, "/api/v1/agent-policies", alice(), MediaType.APPLICATION_JSON,
                json(Map.of("principal_id", this.application, "name", "client MCP tiers sur A", "allowed_projects", List.of(this.projectA))));
        assertThat(policy.getStatus().value()).as("réponse : %s", policy.getResponseBody()).isEqualTo(201);
        JsonNode approvals = body(policy).path("approval_operations");
        assertThat(approvals.isMissingNode() || approvals.isNull() || approvals.isEmpty())
                .as("aucune approval_operations par défaut : %s", policy.getResponseBody()).isTrue();
        assertThat(body(policy).path("allowed_projects").toString()).isEqualTo("[\"" + this.projectA + "\"]");
        assertThat(body(policy).path("created_by").asText()).as("posée par alice, pas par la plateforme").isEqualTo("c7-user-a");

        // Lecture : A oui, B non (la politique refuse avant le RBAC, en le nommant).
        EntityExchangeResult<String> readA = call(HttpMethod.GET, "/api/v1/projects/" + this.projectA, machine(), null, null);
        assertThat(readA.getStatus().value()).as("réponse : %s", readA.getResponseBody()).isEqualTo(200);
        EntityExchangeResult<String> readB = call(HttpMethod.GET, "/api/v1/projects/" + this.projectB, machine(), null, null);
        assertThat(readB.getStatus().value()).as("réponse : %s", readB.getResponseBody()).isEqualTo(403);
        assertThat(readB.getResponseBody()).contains("AGENT_PROJECT_NOT_ALLOWED");

        // Écriture : A passe DIRECTEMENT (200, jamais 202 : aucune approval_operations) ; B est refusé, rien n'est écrit.
        String patch = "[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"par l'Application\"}]";
        EntityExchangeResult<String> writeA = call(HttpMethod.PATCH, "/api/v1/projects/" + this.projectA, machine(), PATCH, patch);
        assertThat(writeA.getStatus().value()).as("réponse : %s", writeA.getResponseBody()).isEqualTo(200);
        assertThat(description(this.projectA)).isEqualTo("par l'Application");
        EntityExchangeResult<String> writeB = call(HttpMethod.PATCH, "/api/v1/projects/" + this.projectB, machine(), PATCH, patch);
        assertThat(writeB.getStatus().value()).as("réponse : %s", writeB.getResponseBody()).isEqualTo(403);
        assertThat(description(this.projectB)).isEqualTo("intouché");

        // Elle ne se donne aucun droit : ni affectation, ni politique, ni nouvelle Application.
        assertThat(call(HttpMethod.POST, "/api/v1/assignments", machine(), ASSIGNMENT, json(Map.of(
                "role_id", PROJECT_CONTRIBUTOR, "principal_type", "client", "principal_id", this.application,
                "resource_type", "project", "resource_id", this.projectB))).getStatus().value())
                .as("s'affecter B").isEqualTo(403);
        assertThat(call(HttpMethod.POST, "/api/v1/agent-policies", machine(), MediaType.APPLICATION_JSON,
                json(Map.of("principal_id", this.application, "allowed_projects", List.of(this.projectB)))).getStatus().value())
                .as("élargir sa politique").isEqualTo(403);
        assertThat(call(HttpMethod.POST, "/api/v1/applications", machine(), APPLICATION,
                json(Map.of("name", "une autre", "description", "G3"))).getStatus().value())
                .as("créer une autre Application").isEqualTo(403);
        assertThat(FullContext.queryString("select count(*) from s_iam.role_assignment where principal_id = '" + this.application
                + "' and resource_id = '" + this.projectB + "'")).isEqualTo("0");

        // La liste des projets qu'elle voit : A, pas B.
        EntityExchangeResult<String> list = call(HttpMethod.GET, "/api/v1/projects", machine(), null, null);
        assertThat(list.getStatus().value()).as("réponse : %s", list.getResponseBody()).isEqualTo(200);
        assertThat(list.getResponseBody()).contains(this.projectA).doesNotContain(this.projectB);
    }
}

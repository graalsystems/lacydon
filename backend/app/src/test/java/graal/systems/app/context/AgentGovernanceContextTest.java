package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.FluxExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * La gouvernance des agents (F8.3 à F8.6, ADR 0080 §6) dans le VRAI contexte, appliquée par graal-api à
 * un jeton machine réel du realm (une identité Project Owner de son projet) : opérations et projets
 * permis, validation humaine ré-authentifiée puis rejeu unique à la même empreinte, révocation à la
 * requête suivante, plafond horaire, fil des appels (liste et SSE).
 */
class AgentGovernanceContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");

    private final ObjectMapper json = new ObjectMapper();
    private String project;
    private String agent;
    private String approver;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        this.project = "c7ag-projet-" + UUID.randomUUID();
        this.agent = "c7ag-agent-" + UUID.randomUUID();
        this.approver = "c7ag-valideur-" + UUID.randomUUID();
        FullContext.sql(
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + this.project + "', '" + TENANT_A + "', 'Projet agents', 'avant', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a')",
                "insert into s_iam.identity(id, tenant_id, type, name, description, secret, created, updated, labels, metadata, locked) values "
                        + "('" + this.agent + "', '" + TENANT_A + "', 'internal', 'agent d''exploitation', 'test', 'secret-de-test', now(), now(), '{}', '{}', false)",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('" + this.approver + "', '" + TENANT_A + "', 'sub-" + this.approver + "', '" + this.approver + "', '***', '" + this.approver + "@graal.test', false, now(), now())",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', '0000-0000-0000-0004', '" + this.agent + "', 'client', '" + this.project + "', 'project', now(), now()), "
                        + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', '0000-0000-0000-0001', '" + this.approver + "', 'user', '" + TENANT_A + "', 'tenant', now(), now())");
    }

    /** Les lignes posées par {@link #seed()} : sans ce ménage, la base partagée des contextes grossit à chaque test
     *  (la carte globale de {@code AssignmentsReadContextTest} dépassait 256 Kio). */
    @AfterEach
    void forget() {
        FullContext.sql(
                "delete from s_iam.role_assignment where principal_id in ('" + this.agent + "', '" + this.approver + "')",
                "delete from s_iam.\"user\" where id = '" + this.approver + "'",
                "delete from s_iam.identity where id = '" + this.agent + "'");
    }

    private String agentToken() {
        return FullContext.clientToken(FullContext.REALM_A, this.agent);
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private String approverToken(Instant authTime) {
        return FullContext.token(FullContext.REALM_A, "sub-" + this.approver, FullContext.UI_CLIENT, Map.of("auth_time", authTime.getEpochSecond()));
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, String token, Object body, Map<String, String> headers) {
        WebTestClient.RequestBodySpec spec = this.client.method(method).uri(uri).accept(MediaType.ALL)
                .header("Authorization", "Bearer " + token).header("X-Tenant", TENANT_A);
        for (Map.Entry<String, String> h : headers.entrySet()) {
            spec = spec.header(h.getKey(), h.getValue());
        }
        if (body instanceof String patch) {
            return spec.contentType(PATCH).bodyValue(patch).exchange().expectBody(String.class).returnResult();
        }
        if (body != null) {
            return spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange().expectBody(String.class).returnResult();
        }
        return spec.exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, String token, Object body) {
        return call(method, uri, token, body, Map.of());
    }

    private JsonNode body(EntityExchangeResult<String> r) {
        return this.json.readTree(r.getResponseBody() == null ? "{}" : r.getResponseBody());
    }

    private static String patch(String description) {
        return "[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"" + description + "\"}]";
    }

    private String description() {
        return FullContext.queryString("select description from s_system.project where id = '" + this.project + "'");
    }

    private String policy(Map<String, Object> body) {
        EntityExchangeResult<String> created = call(HttpMethod.POST, "/api/v1/agent-policies", alice(), body);
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        return body(created).path("id").asText();
    }

    @Test
    @DisplayName("une écriture soumise à validation attend un humain ré-authentifié, puis passe UNE fois, à la même empreinte")
    void aSensitiveWriteWaitsForAReauthenticatedHuman() {
        io.micrometer.core.instrument.MeterRegistry registry = this.context.getBean(io.micrometer.core.instrument.MeterRegistry.class);
        java.util.function.Function<String, Double> decisions = d -> {
            io.micrometer.core.instrument.Counter c = registry.find("graal.agent.decisions").tag("decision", d).counter();
            return c == null ? 0.0 : c.count();
        };
        double deniedBefore = decisions.apply("deny");
        double approvalsBefore = decisions.apply("approval");
        double replaysBefore = decisions.apply("replay");
        assertThat(call(HttpMethod.GET, "/api/v1/projects/" + this.project, agentToken(), null).getStatus().value())
                .as("sans politique, l'agent travaille comme avant").isEqualTo(200);
        policy(Map.of("principal_id", this.agent, "allowed_operations", List.of("find*", "updateProject"),
                "approval_operations", List.of("updateProject")));

        assertThat(call(HttpMethod.GET, "/api/v1/projects/" + this.project, agentToken(), null).getStatus().value()).isEqualTo(200);
        EntityExchangeResult<String> delete = call(HttpMethod.DELETE, "/api/v1/projects/" + this.project, agentToken(), null);
        assertThat(delete.getStatus().value()).isEqualTo(403);
        assertThat(delete.getResponseBody()).contains("AGENT_OPERATION_NOT_ALLOWED");

        EntityExchangeResult<String> asked = call(HttpMethod.PATCH, "/api/v1/projects/" + this.project, agentToken(), patch("apres"));
        assertThat(asked.getStatus().value()).as(asked.getResponseBody()).isEqualTo(202);
        String approval = body(asked).path("approval_id").asText();
        assertThat(body(asked).path("code").asText()).isEqualTo("approval_required");
        assertThat(description()).as("rien n'est exécuté avant la validation").isEqualTo("avant");
        assertThat(FullContext.queryString("select body_sealed from s_ai.agent_approval where id = '" + approval + "'")).startsWith("enc:v2:");

        JsonNode seen = body(call(HttpMethod.GET, "/api/v1/approvals/" + approval, agentToken(), null));
        assertThat(seen.path("status").asText()).as("l'agent suit sa demande").isEqualTo("pending");
        assertThat(call(HttpMethod.PATCH, "/api/v1/projects/" + this.project, agentToken(), patch("apres"), Map.of("X-Graal-Approval", approval))
                .getStatus().value()).as("rejouée trop tôt").isEqualTo(409);

        JsonNode listed = body(call(HttpMethod.GET, "/api/v1/approvals?status=pending&project_id=" + this.project, approverToken(Instant.now()), null));
        assertThat(listed.toString()).contains(approval);
        assertThat(body(call(HttpMethod.GET, "/api/v1/approvals/" + approval, approverToken(Instant.now()), null)).path("body").asText())
                .as("l'approbateur voit ce qu'il valide").contains("apres");
        assertThat(call(HttpMethod.GET, "/api/v1/approvals?status=pending", FullContext.userToken(FullContext.REALM_A, "sub-c"), null).getStatus().value())
                .isEqualTo(403);

        EntityExchangeResult<String> byAuthor = call(HttpMethod.POST, "/api/v1/approvals/" + approval + "/approve",
                FullContext.token(FullContext.REALM_A, "sub-a", FullContext.UI_CLIENT, Map.of("auth_time", Instant.now().getEpochSecond())), Map.of());
        assertThat(byAuthor.getStatus().value()).as("l'auteur de la politique ne valide pas").isEqualTo(403);
        assertThat(byAuthor.getResponseBody()).contains("APPROVER_IS_AGENT_OWNER");
        EntityExchangeResult<String> stale = call(HttpMethod.POST, "/api/v1/approvals/" + approval + "/approve",
                approverToken(Instant.now().minus(Duration.ofHours(1))), Map.of());
        assertThat(stale.getStatus().value()).as("une session ancienne ne valide pas").isEqualTo(401);
        assertThat(stale.getResponseBody()).contains("REAUTHENTICATION_REQUIRED");
        assertThat(call(HttpMethod.POST, "/api/v1/approvals/" + approval + "/approve", agentToken(), Map.of()).getStatus().value())
                .as("un agent ne valide jamais").isEqualTo(403);
        EntityExchangeResult<String> approved = call(HttpMethod.POST, "/api/v1/approvals/" + approval + "/approve", approverToken(Instant.now()),
                Map.of("comment", "ok pour la démo"));
        assertThat(approved.getStatus().value()).as(approved.getResponseBody()).isEqualTo(200);
        assertThat(body(approved).path("status").asText()).isEqualTo("approved");

        assertThat(call(HttpMethod.PATCH, "/api/v1/projects/" + this.project, agentToken(), patch("autre chose"), Map.of("X-Graal-Approval", approval))
                .getResponseBody()).as("une autre requête que celle validée").contains("APPROVAL_MISMATCH");
        EntityExchangeResult<String> replay = call(HttpMethod.PATCH, "/api/v1/projects/" + this.project, agentToken(), patch("apres"), Map.of("X-Graal-Approval", approval));
        assertThat(replay.getStatus().value()).as(replay.getResponseBody()).isEqualTo(200);
        assertThat(description()).isEqualTo("apres");
        assertThat(call(HttpMethod.PATCH, "/api/v1/projects/" + this.project, agentToken(), patch("apres"), Map.of("X-Graal-Approval", approval))
                .getResponseBody()).as("une validation ne sert qu'une fois").contains("APPROVAL_ALREADY_USED");
        // Le statut du rejeu est écrit APRÈS la réponse, détaché (AgentPolicyWebFilter, port.record(...).subscribe) : lu tout
        // de suite, il manquait parfois (CI Tekton du 2026-11-25, graal-api-x499m : « but was: null »). Attendu au plus 5 s.
        String outcome = null;
        for (int i = 0; i < 50 && !"consumed:200".equals(outcome); i++) {
            outcome = FullContext.queryString("select status || ':' || outcome_status from s_ai.agent_approval where id = '" + approval + "'");
            if (!"consumed:200".equals(outcome)) {
                java.util.concurrent.locks.LockSupport.parkNanos(Duration.ofMillis(100).toNanos());
            }
        }
        assertThat(outcome).isEqualTo("consumed:200");
        // graal.agent.decisions : la décision APPLIQUÉE, sans agent, projet ni locataire en tag.
        assertThat(decisions.apply("deny") - deniedBefore).as("DELETE refusé, rejeu trop tôt, autre requête, rejeu de trop").isGreaterThanOrEqualTo(2);
        assertThat(decisions.apply("approval") - approvalsBefore).isEqualTo(1);
        assertThat(decisions.apply("replay") - replaysBefore).isEqualTo(1);
        assertThat(registry.get("graal.agent.decisions").counters()).allSatisfy(c -> assertThat(c.getId().getTags())
                .extracting(io.micrometer.core.instrument.Tag::getKey).containsExactly("decision"));
        assertThat(FullContext.queryString("select count(*) from s_iam.audit_action where principal_id in ('" + this.agent + "', '" + this.approver + "')"))
                .as("les deux acteurs sont au journal d'audit").isNotEqualTo("0");
    }

    @Test
    @DisplayName("révocation à la requête suivante, projets et plafond horaire ; le fil des appels, en liste et en direct")
    void revocationProjectsRateAndLiveFeed() {
        String id = policy(Map.of("principal_id", this.agent, "allowed_projects", List.of(this.project)));
        assertThat(call(HttpMethod.GET, "/api/v1/projects/" + this.project, agentToken(), null).getStatus().value()).isEqualTo(200);
        EntityExchangeResult<String> elsewhere = call(HttpMethod.GET, "/api/v1/projects/c7-projet-a", agentToken(), null);
        assertThat(elsewhere.getStatus().value()).isEqualTo(403);
        assertThat(elsewhere.getResponseBody()).contains("AGENT_PROJECT_NOT_ALLOWED");

        String token = agentToken();
        assertThat(call(HttpMethod.POST, "/api/v1/agent-policies/" + id + "/revocation", alice(), Map.of("reason", "incident")).getStatus().value()).isEqualTo(200);
        EntityExchangeResult<String> revoked = call(HttpMethod.GET, "/api/v1/projects/" + this.project, token, null);
        assertThat(revoked.getStatus().value()).as("le MÊME jeton, encore valide, est refusé").isEqualTo(403);
        assertThat(revoked.getResponseBody()).contains("AGENT_REVOKED").contains("incident");
        assertThat(call(HttpMethod.DELETE, "/api/v1/agent-policies/" + id + "/revocation", alice(), null).getStatus().value()).isEqualTo(200);
        assertThat(call(HttpMethod.GET, "/api/v1/projects/" + this.project, token, null).getStatus().value()).isEqualTo(200);

        assertThat(call(HttpMethod.PUT, "/api/v1/agent-policies/" + id, alice(), Map.of("max_requests_per_hour", 2)).getStatus().value()).isEqualTo(200);
        EntityExchangeResult<String> limited = call(HttpMethod.GET, "/api/v1/projects/" + this.project, token, null);
        assertThat(limited.getStatus().value()).as("deux appels permis déjà comptés dans l'heure").isEqualTo(429);
        assertThat(limited.getResponseHeaders().getFirst("Retry-After")).isEqualTo("60");
        assertThat(call(HttpMethod.PUT, "/api/v1/agent-policies/" + id, FullContext.userToken(FullContext.REALM_A, "sub-c"), Map.of("max_requests_per_hour", 1000))
                .getStatus().value()).isEqualTo(403);
        assertThat(call(HttpMethod.PUT, "/api/v1/agent-policies/" + id, alice(), Map.of("max_requests_per_hour", 1000)).getStatus().value()).isEqualTo(200);

        JsonNode feed = body(call(HttpMethod.GET, "/api/v1/agent-activity?principal_id=" + this.agent, alice(), null));
        assertThat(feed.toString()).contains("\"outcome\":\"denied\"").contains("AGENT_REVOKED").contains("AGENT_RATE_LIMITED").contains("\"outcome\":\"allowed\"");
        assertThat(call(HttpMethod.GET, "/api/v1/agent-activity", FullContext.userToken(FullContext.REALM_A, "sub-c"), null).getStatus().value()).isEqualTo(403);
        JsonNode agents = body(call(HttpMethod.GET, "/api/v1/agents", alice(), null));
        assertThat(agents.toString()).contains(this.agent).contains("agent d'exploitation");

        FluxExchangeResult<String> live = this.client.get().uri("/api/v1/agent-activity/stream?project_id=" + this.project)
                .header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A).accept(MediaType.TEXT_EVENT_STREAM)
                .exchange().expectStatus().isOk().returnResult(String.class);
        Flux<String> events = live.getResponseBody();
        new Thread(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            call(HttpMethod.GET, "/api/v1/projects/" + this.project, token, null);
        }).start();
        String first = events.filter(e -> e.contains(this.agent)).blockFirst(Duration.ofSeconds(15));
        assertThat(first).contains("findProjectById").contains("\"outcome\":\"allowed\"");
        assertThat(this.client.get().uri("/api/v1/agent-activity/stream").header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-c"))
                .header("X-Tenant", TENANT_A).accept(MediaType.TEXT_EVENT_STREAM).exchange().returnResult(String.class).getStatus().value()).isEqualTo(403);
    }
}

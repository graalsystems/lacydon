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
import org.springframework.test.web.reactive.server.WebTestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The sovereign LLM gateway (F7.6, ADR 0080) in the REAL context, against a deterministic fake OpenAI
 * server ({@link FakeLlmServer}, platform provider of the harness): permissions, masking of
 * personal data, project keys (and their confinement to {@code /llm/v1/}), budget and 429,
 * SSE stream, vectors, upstream failure, model alias of a tenant, usage log.
 */
class LlmGatewayContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String CHAT = "/api/v1/llm/v1/chat/completions";
    static final String VALID_IBAN = "FR76 3000 6000 0112 3456 7890 189";

    private final ObjectMapper json = new ObjectMapper();
    private String project;
    private String reader;
    private String contributor;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FakeLlmServer.get().reset();
        this.project = "c7ia-project-" + UUID.randomUUID();
        this.reader = "c7ia-reader-" + UUID.randomUUID();
        this.contributor = "c7ia-contrib-" + UUID.randomUUID();
        FullContext.sql(
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + this.project + "', '" + TENANT_A + "', 'Project IA', 'gateway', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a')",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('" + this.reader + "', '" + TENANT_A + "', 'sub-" + this.reader + "', '" + this.reader + "', '***', '" + this.reader + "@graal.test', false, now(), now()), "
                        + "('" + this.contributor + "', '" + TENANT_A + "', 'sub-" + this.contributor + "', '" + this.contributor + "', '***', '" + this.contributor + "@graal.test', false, now(), now())",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', '0000-0000-0000-0007', '" + this.reader + "', 'user', '" + this.project + "', 'project', now(), now()), "
                        + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', '0000-0000-0000-0005', '" + this.contributor + "', 'user', '" + this.project + "', 'project', now(), now())");
    }

    /** The rows set by {@link #seed()}: without this cleanup, the shared database of the contexts grows with each test
     *  (the global map of {@code AssignmentsReadContextTest} exceeded 256 KiB). */
    @AfterEach
    void forget() {
        FullContext.sql(
                "delete from s_iam.role_assignment where principal_id in ('" + this.reader + "', '" + this.contributor + "')",
                "delete from s_iam.\"user\" where id in ('" + this.reader + "', '" + this.contributor + "')");
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private static String carole() {
        return FullContext.userToken(FullContext.REALM_A, "sub-c");
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, String token, String project, Object body) {
        WebTestClient.RequestBodySpec spec = this.client.method(method).uri(uri).accept(MediaType.ALL);
        if (token != null) {
            spec = spec.header("Authorization", "Bearer " + token);
        }
        if (token != null && !token.startsWith("gk1.")) {
            spec = spec.header("X-Tenant", TENANT_A);
        }
        if (project != null) {
            spec = spec.header("X-Graal-Project", project);
        }
        if (body != null) {
            return spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange().expectBody(String.class).returnResult();
        }
        return spec.exchange().expectBody(String.class).returnResult();
    }

    private JsonNode body(EntityExchangeResult<String> result) {
        return this.json.readTree(result.getResponseBody() == null ? "{}" : result.getResponseBody());
    }

    private static Map<String, Object> chat(String content) {
        return Map.of("model", FakeLlmServer.CHAT_MODEL, "messages", List.of(Map.of("role", "user", "content", content)));
    }

    @Test
    @DisplayName("a completion goes through the gateway, and the model sees neither the IBAN nor the email address")
    void aCompletionReachesTheModelWithPersonalDataMasked() {
        EntityExchangeResult<String> r = call(HttpMethod.POST, CHAT, alice(), this.project,
                chat("My IBAN is " + VALID_IBAN + ", write to jean.dupont@example.fr"));
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        JsonNode answer = body(r);
        assertThat(answer.path("model").asText()).isEqualTo(FakeLlmServer.CHAT_MODEL);
        assertThat(answer.path("choices").get(0).path("message").path("content").asText()).startsWith("Simulated response");
        assertThat(r.getResponseHeaders().getFirst("X-Graal-Pii-Masked")).isEqualTo("2");
        String seen = String.valueOf(FakeLlmServer.get().lastRequest().get("messages"));
        assertThat(seen).contains("[IBAN]").contains("[EMAIL]").doesNotContain("FR76").doesNotContain("jean.dupont");
        assertThat(FullContext.queryString("select count(*) from s_ai.llm_usage where project_id = '" + this.project
                + "' and status = 200 and pii_masked = 2 and model = '" + FakeLlmServer.CHAT_MODEL + "'")).isEqualTo("1");
        // the usage log contains NO content: only metadata
        assertThat(FullContext.queryString("select to_jsonb(u)::text from s_ai.llm_usage u where project_id = '" + this.project + "'"))
                .doesNotContain("IBAN").doesNotContain("Simulated");
        // F9.8: the LLM provider is a THIRD PARTY — its client is not instrumented, no traceparent is sent.
        assertThat(FakeLlmServer.get().traceparents()).isNotEmpty().allMatch(String::isEmpty);
        // graal.llm.*: the platform model as tag (bounded list), neither project nor tenant.
        io.micrometer.core.instrument.MeterRegistry registry = this.context.getBean(io.micrometer.core.instrument.MeterRegistry.class);
        assertThat(registry.get("graal.llm.requests").tag("model", FakeLlmServer.CHAT_MODEL).tag("outcome", "ok").timer().count()).isPositive();
        assertThat(registry.get("graal.llm.tokens").tag("model", FakeLlmServer.CHAT_MODEL).tag("direction", "in").counter().count()).isPositive();
        assertThat(registry.get("graal.llm.requests").timers()).allSatisfy(t -> assertThat(t.getId().getTags())
                .extracting(io.micrometer.core.instrument.Tag::getKey).containsExactlyInAnyOrder("model", "outcome"));
    }

    @Test
    @DisplayName("without the permission, without a project, on another tenant's project or an unknown model: explicit refusals in OpenAI format")
    void refusalsAreNamedInTheOpenAiFormat() {
        EntityExchangeResult<String> carole = call(HttpMethod.POST, CHAT, carole(), this.project, chat("bonjour"));
        assertThat(carole.getStatus().value()).isEqualTo(403);
        assertThat(body(carole).path("error").path("code").asText()).isEqualTo("permission_denied");

        EntityExchangeResult<String> reader = call(HttpMethod.POST, CHAT, FullContext.userToken(FullContext.REALM_A, "sub-" + this.reader), this.project, chat("bonjour"));
        assertThat(reader.getStatus().value()).as("a Project Reader does not call the model").isEqualTo(403);

        EntityExchangeResult<String> contributor = call(HttpMethod.POST, CHAT, FullContext.userToken(FullContext.REALM_A, "sub-" + this.contributor), this.project, chat("bonjour"));
        assertThat(contributor.getStatus().value()).as("a Project Contributor calls it").isEqualTo(200);

        EntityExchangeResult<String> noProject = call(HttpMethod.POST, CHAT, alice(), null, chat("bonjour"));
        assertThat(noProject.getStatus().value()).isEqualTo(400);
        assertThat(body(noProject).path("error").path("code").asText()).isEqualTo("project_required");

        EntityExchangeResult<String> otherTenant = call(HttpMethod.POST, CHAT, alice(), "c7-project-b", chat("bonjour"));
        assertThat(otherTenant.getStatus().value()).as("another tenant's project does not exist here").isEqualTo(404);

        EntityExchangeResult<String> unknown = call(HttpMethod.POST, CHAT, alice(), this.project,
                Map.of("model", "unknown", "messages", List.of(Map.of("role", "user", "content", "x"))));
        assertThat(unknown.getStatus().value()).isEqualTo(404);
        assertThat(body(unknown).path("error").path("code").asText()).isEqualTo("model_not_found");

        EntityExchangeResult<String> noMessages = call(HttpMethod.POST, CHAT, alice(), this.project, Map.of("model", FakeLlmServer.CHAT_MODEL));
        assertThat(noMessages.getStatus().value()).isEqualTo(400);
        assertThat(FakeLlmServer.get().requests()).as("no refusal reaches the model").hasSize(1);
    }

    @Test
    @DisplayName("a project key serves the gateway without X-Tenant, opens nothing else, and can be revoked")
    void aProjectKeyOnlyOpensTheGatewayAndCanBeRevoked() {
        EntityExchangeResult<String> created = call(HttpMethod.POST, "/api/v1/llm/keys", alice(), null, Map.of("project_id", this.project, "name", "continue"));
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        JsonNode key = body(created);
        String token = key.path("key").asText();
        assertThat(token).startsWith("gk1." + TENANT_A + ".");
        assertThat(FullContext.queryString("select secret_hash from s_ai.llm_key where id = '" + key.path("id").asText() + "'"))
                .as("only the fingerprint is kept").doesNotContain(token.substring(token.lastIndexOf('.') + 1));

        EntityExchangeResult<String> withKey = call(HttpMethod.POST, CHAT, token, null, chat("bonjour"));
        assertThat(withKey.getStatus().value()).as(withKey.getResponseBody()).isEqualTo(200);
        assertThat(FullContext.queryString("select principal_type || ':' || key_id from s_ai.llm_usage where project_id = '" + this.project + "'"))
                .isEqualTo("llm-key:" + key.path("id").asText());
        EntityExchangeResult<String> models = call(HttpMethod.GET, "/api/v1/llm/v1/models", token, null, null);
        assertThat(models.getStatus().value()).isEqualTo(200);
        assertThat(models.getResponseBody()).contains(FakeLlmServer.CHAT_MODEL).contains(FakeLlmServer.EMBEDDING_MODEL);

        EntityExchangeResult<String> elsewhere = this.client.get().uri("/api/v1/projects").header("Authorization", "Bearer " + token)
                .header("X-Tenant", TENANT_A).exchange().expectBody(String.class).returnResult();
        assertThat(elsewhere.getStatus().value()).as("a key is not an API token").isEqualTo(401);
        EntityExchangeResult<String> otherProject = call(HttpMethod.POST, CHAT, token, "c7-project-a", chat("bonjour"));
        assertThat(otherProject.getStatus().value()).as("a key does not pay for another project").isEqualTo(403);

        EntityExchangeResult<String> listedByCarole = call(HttpMethod.GET, "/api/v1/llm/keys?project_id=" + this.project, carole(), null, null);
        assertThat(listedByCarole.getStatus().value()).isEqualTo(403);
        EntityExchangeResult<String> revokedByCarole = call(HttpMethod.DELETE, "/api/v1/llm/keys/" + key.path("id").asText(), carole(), null, null);
        assertThat(revokedByCarole.getStatus().value()).as("anti-oracle: absent for whoever does not manage it").isEqualTo(404);

        assertThat(call(HttpMethod.DELETE, "/api/v1/llm/keys/" + key.path("id").asText(), alice(), null, null).getStatus().value()).isEqualTo(204);
        EntityExchangeResult<String> afterRevocation = call(HttpMethod.POST, CHAT, token, null, chat("bonjour"));
        assertThat(afterRevocation.getStatus().value()).as("revoked: refused on the next request").isEqualTo(401);
        EntityExchangeResult<String> forged = call(HttpMethod.POST, CHAT, token.substring(0, token.length() - 2) + "xx", null, chat("bonjour"));
        assertThat(forged.getStatus().value()).isEqualTo(401);
    }

    @Test
    @DisplayName("an exhausted budget returns 429 with Retry-After, without calling the model")
    void anExhaustedBudgetAnswers429() {
        EntityExchangeResult<String> set = call(HttpMethod.PUT, "/api/v1/llm/budgets/" + this.project, alice(), null, Map.of("token_limit", 40, "period", "day"));
        assertThat(set.getStatus().value()).as(set.getResponseBody()).isEqualTo(200);
        assertThat(body(set).path("token_limit").asLong()).isEqualTo(40);
        assertThat(call(HttpMethod.PUT, "/api/v1/llm/budgets/" + this.project, carole(), null, Map.of("token_limit", 1_000_000)).getStatus().value())
                .as("a member without the permission does not raise their limit").isEqualTo(403);

        Map<String, Object> small = Map.of("model", FakeLlmServer.CHAT_MODEL, "max_tokens", 10, "messages", List.of(Map.of("role", "user", "content", "court")));
        EntityExchangeResult<String> first = call(HttpMethod.POST, CHAT, alice(), this.project, small);
        assertThat(first.getStatus().value()).as(first.getResponseBody()).isEqualTo(200);
        EntityExchangeResult<String> second = call(HttpMethod.POST, CHAT, alice(), this.project, Map.of("model", FakeLlmServer.CHAT_MODEL, "max_tokens", 30,
                "messages", List.of(Map.of("role", "user", "content", "a bit longer"))));
        assertThat(second.getStatus().value()).as(second.getResponseBody()).isEqualTo(429);
        assertThat(body(second).path("error").path("code").asText()).isEqualTo("llm_quota_exceeded");
        assertThat(Long.parseLong(second.getResponseHeaders().getFirst("Retry-After"))).isPositive();
        assertThat(FakeLlmServer.get().requests()).as("the second call does not reach the model").hasSize(1);

        JsonNode view = body(call(HttpMethod.GET, "/api/v1/llm/budgets/" + this.project, alice(), null, null));
        assertThat(view.path("consumption").path("used").asLong()).isPositive();
        assertThat(view.path("consumption").path("reserved").asLong()).as("the reservation is returned after the call").isZero();
        assertThat(call(HttpMethod.GET, "/api/v1/llm/budgets/" + this.project, FullContext.userToken(FullContext.REALM_A, "sub-" + this.reader), null, null)
                .getStatus().value()).as("a Project Reader reads their project's budget").isEqualTo(200);
    }

    @Test
    @DisplayName("the SSE stream, the vectors and an upstream failure")
    void streamingEmbeddingsAndUpstreamFailure() {
        EntityExchangeResult<String> stream = call(HttpMethod.POST, CHAT, alice(), this.project,
                Map.of("model", FakeLlmServer.CHAT_MODEL, "stream", true, "messages", List.of(Map.of("role", "user", "content", "raconte"))));
        assertThat(stream.getStatus().value()).isEqualTo(200);
        assertThat(stream.getResponseHeaders().getContentType().isCompatibleWith(MediaType.TEXT_EVENT_STREAM)).isTrue();
        assertThat(stream.getResponseBody()).contains("chat.completion.chunk").contains("[DONE]").contains("\"model\":\"" + FakeLlmServer.CHAT_MODEL + "\"");
        assertThat(FakeLlmServer.get().lastRequest()).containsEntry("stream", true);

        EntityExchangeResult<String> vectors = call(HttpMethod.POST, "/api/v1/llm/v1/embeddings", alice(), this.project,
                Map.of("model", FakeLlmServer.EMBEDDING_MODEL, "input", List.of("first text", "second text")));
        assertThat(vectors.getStatus().value()).as(vectors.getResponseBody()).isEqualTo(200);
        JsonNode data = body(vectors).path("data");
        assertThat(data.size()).isEqualTo(2);
        assertThat(data.get(1).path("embedding").size()).isEqualTo(FakeLlmServer.DIMENSION);

        EntityExchangeResult<String> down = call(HttpMethod.POST, CHAT, alice(), this.project,
                Map.of("model", "outage", "messages", List.of(Map.of("role", "user", "content", "x"))));
        assertThat(down.getStatus().value()).isEqualTo(502);
        assertThat(body(down).path("error").path("code").asText()).isEqualTo("upstream_error");
        assertThat(FullContext.queryString("select count(*) from s_ai.llm_usage where project_id = '" + this.project + "' and status = 502"))
                .as("the failure is logged").isEqualTo("1");
    }

    @Test
    @DisplayName("a tenant declares its servers and exposes a model under its own alias")
    void aTenantDeclaresProvidersAndAliases() {
        JsonNode providers = body(call(HttpMethod.GET, "/api/v1/llm/providers", alice(), null, null));
        assertThat(providers.toString()).contains("\"id\":\"platform\"");
        assertThat(call(HttpMethod.GET, "/api/v1/llm/providers", carole(), null, null).getStatus().value()).isEqualTo(403);

        EntityExchangeResult<String> created = call(HttpMethod.POST, "/api/v1/llm/providers", alice(), null,
                Map.of("name", "vllm-" + UUID.randomUUID(), "kind", "vllm", "base_url", "http://127.0.0.1:9/v1", "api_key", "test-upstream-key"));
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        JsonNode provider = body(created);
        assertThat(provider.path("has_api_key").asBoolean()).isTrue();
        assertThat(created.getResponseBody()).doesNotContain("test-upstream-key");
        assertThat(FullContext.queryString("select api_key from s_ai.llm_provider where id = '" + provider.path("id").asText() + "'"))
                .as("sealed by the vault").startsWith("enc:v2:");
        JsonNode check = body(call(HttpMethod.POST, "/api/v1/llm/providers/" + provider.path("id").asText() + "/check", alice(), null, null));
        assertThat(check.path("reachable").asBoolean()).as("loopback is refused for a tenant's server").isFalse();

        String alias = "alias-" + UUID.randomUUID().toString().substring(0, 8);
        EntityExchangeResult<String> model = call(HttpMethod.POST, "/api/v1/llm/models", alice(), null,
                Map.of("name", alias, "provider_id", "platform", "upstream_model", FakeLlmServer.CHAT_MODEL));
        assertThat(model.getStatus().value()).as(model.getResponseBody()).isEqualTo(201);
        EntityExchangeResult<String> viaAlias = call(HttpMethod.POST, CHAT, alice(), this.project,
                Map.of("model", alias, "messages", List.of(Map.of("role", "user", "content", "x"))));
        assertThat(viaAlias.getStatus().value()).as(viaAlias.getResponseBody()).isEqualTo(200);
        assertThat(body(viaAlias).path("model").asText()).isEqualTo(alias);
        assertThat(FakeLlmServer.get().lastRequest()).as("the upstream receives its own name").containsEntry("model", FakeLlmServer.CHAT_MODEL);
        // The alias is chosen by the tenant: it never becomes a tag value (one series per tenant).
        io.micrometer.core.instrument.MeterRegistry registry = this.context.getBean(io.micrometer.core.instrument.MeterRegistry.class);
        assertThat(registry.find("graal.llm.requests").tag("model", alias).timer()).isNull();
        assertThat(registry.get("graal.llm.requests").tag("model", "tenant").tag("outcome", "ok").timer().count()).isPositive();

        assertThat(call(HttpMethod.DELETE, "/api/v1/llm/models/" + body(model).path("id").asText(), alice(), null, null).getStatus().value()).isEqualTo(204);
        assertThat(call(HttpMethod.DELETE, "/api/v1/llm/providers/" + provider.path("id").asText(), alice(), null, null).getStatus().value()).isEqualTo(204);
        assertThat(call(HttpMethod.DELETE, "/api/v1/llm/providers/platform", alice(), null, null).getStatus().value()).isEqualTo(400);

        JsonNode usages = body(call(HttpMethod.GET, "/api/v1/llm/usages?project_id=" + this.project, alice(), null, null));
        assertThat(usages.isArray()).isTrue();
        assertThat(usages.size()).isEqualTo(1);
        assertThat(call(HttpMethod.GET, "/api/v1/llm/usages", carole(), null, null).getStatus().value()).isEqualTo(403);
    }
}

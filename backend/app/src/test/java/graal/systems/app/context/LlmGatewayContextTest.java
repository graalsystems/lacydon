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
 * La passerelle LLM souveraine (F7.6, ADR 0080) dans le VRAI contexte, contre un faux serveur OpenAI
 * déterministe ({@link FakeLlmServer}, fournisseur de plateforme du harnais) : droits, masquage des
 * données personnelles, clés de projet (et leur cantonnement à {@code /llm/v1/}), budget et 429,
 * flux SSE, vecteurs, panne de l'amont, alias de modèle d'un locataire, journal d'usage.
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
        this.project = "c7ia-projet-" + UUID.randomUUID();
        this.reader = "c7ia-lecteur-" + UUID.randomUUID();
        this.contributor = "c7ia-contrib-" + UUID.randomUUID();
        FullContext.sql(
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + this.project + "', '" + TENANT_A + "', 'Projet IA', 'passerelle', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a')",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('" + this.reader + "', '" + TENANT_A + "', 'sub-" + this.reader + "', '" + this.reader + "', '***', '" + this.reader + "@graal.test', false, now(), now()), "
                        + "('" + this.contributor + "', '" + TENANT_A + "', 'sub-" + this.contributor + "', '" + this.contributor + "', '***', '" + this.contributor + "@graal.test', false, now(), now())",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', '0000-0000-0000-0007', '" + this.reader + "', 'user', '" + this.project + "', 'project', now(), now()), "
                        + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', '0000-0000-0000-0005', '" + this.contributor + "', 'user', '" + this.project + "', 'project', now(), now())");
    }

    /** Les lignes posées par {@link #seed()} : sans ce ménage, la base partagée des contextes grossit à chaque test
     *  (la carte globale de {@code AssignmentsReadContextTest} dépassait 256 Kio). */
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
    @DisplayName("une complétion passe par la passerelle, et le modèle ne voit ni l'IBAN ni le courriel")
    void aCompletionReachesTheModelWithPersonalDataMasked() {
        EntityExchangeResult<String> r = call(HttpMethod.POST, CHAT, alice(), this.project,
                chat("Mon IBAN est " + VALID_IBAN + ", écrivez à jean.dupont@exemple.fr"));
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        JsonNode answer = body(r);
        assertThat(answer.path("model").asText()).isEqualTo(FakeLlmServer.CHAT_MODEL);
        assertThat(answer.path("choices").get(0).path("message").path("content").asText()).startsWith("Réponse simulée");
        assertThat(r.getResponseHeaders().getFirst("X-Graal-Pii-Masked")).isEqualTo("2");
        String seen = String.valueOf(FakeLlmServer.get().lastRequest().get("messages"));
        assertThat(seen).contains("[IBAN]").contains("[COURRIEL]").doesNotContain("FR76").doesNotContain("jean.dupont");
        assertThat(FullContext.queryString("select count(*) from s_ai.llm_usage where project_id = '" + this.project
                + "' and status = 200 and pii_masked = 2 and model = '" + FakeLlmServer.CHAT_MODEL + "'")).isEqualTo("1");
        // le journal d'usage ne contient AUCUN contenu : seulement des métadonnées
        assertThat(FullContext.queryString("select to_jsonb(u)::text from s_ai.llm_usage u where project_id = '" + this.project + "'"))
                .doesNotContain("IBAN").doesNotContain("simulée");
        // F9.8 : le fournisseur LLM est un TIERS — son client n'est pas instrumenté, aucun traceparent ne part.
        assertThat(FakeLlmServer.get().traceparents()).isNotEmpty().allMatch(String::isEmpty);
        // graal.llm.* : le modèle de la plateforme en tag (liste bornée), ni projet ni locataire.
        io.micrometer.core.instrument.MeterRegistry registry = this.context.getBean(io.micrometer.core.instrument.MeterRegistry.class);
        assertThat(registry.get("graal.llm.requests").tag("model", FakeLlmServer.CHAT_MODEL).tag("outcome", "ok").timer().count()).isPositive();
        assertThat(registry.get("graal.llm.tokens").tag("model", FakeLlmServer.CHAT_MODEL).tag("direction", "in").counter().count()).isPositive();
        assertThat(registry.get("graal.llm.requests").timers()).allSatisfy(t -> assertThat(t.getId().getTags())
                .extracting(io.micrometer.core.instrument.Tag::getKey).containsExactlyInAnyOrder("model", "outcome"));
    }

    @Test
    @DisplayName("sans droit, sans projet, sur un projet d'un autre locataire ou un modèle inconnu : refus nommés au format OpenAI")
    void refusalsAreNamedInTheOpenAiFormat() {
        EntityExchangeResult<String> carole = call(HttpMethod.POST, CHAT, carole(), this.project, chat("bonjour"));
        assertThat(carole.getStatus().value()).isEqualTo(403);
        assertThat(body(carole).path("error").path("code").asText()).isEqualTo("permission_denied");

        EntityExchangeResult<String> reader = call(HttpMethod.POST, CHAT, FullContext.userToken(FullContext.REALM_A, "sub-" + this.reader), this.project, chat("bonjour"));
        assertThat(reader.getStatus().value()).as("un Project Reader n'appelle pas le modèle").isEqualTo(403);

        EntityExchangeResult<String> contributor = call(HttpMethod.POST, CHAT, FullContext.userToken(FullContext.REALM_A, "sub-" + this.contributor), this.project, chat("bonjour"));
        assertThat(contributor.getStatus().value()).as("un Project Contributor l'appelle").isEqualTo(200);

        EntityExchangeResult<String> noProject = call(HttpMethod.POST, CHAT, alice(), null, chat("bonjour"));
        assertThat(noProject.getStatus().value()).isEqualTo(400);
        assertThat(body(noProject).path("error").path("code").asText()).isEqualTo("project_required");

        EntityExchangeResult<String> otherTenant = call(HttpMethod.POST, CHAT, alice(), "c7-projet-b", chat("bonjour"));
        assertThat(otherTenant.getStatus().value()).as("le projet d'un autre locataire n'existe pas ici").isEqualTo(404);

        EntityExchangeResult<String> unknown = call(HttpMethod.POST, CHAT, alice(), this.project,
                Map.of("model", "inconnu", "messages", List.of(Map.of("role", "user", "content", "x"))));
        assertThat(unknown.getStatus().value()).isEqualTo(404);
        assertThat(body(unknown).path("error").path("code").asText()).isEqualTo("model_not_found");

        EntityExchangeResult<String> noMessages = call(HttpMethod.POST, CHAT, alice(), this.project, Map.of("model", FakeLlmServer.CHAT_MODEL));
        assertThat(noMessages.getStatus().value()).isEqualTo(400);
        assertThat(FakeLlmServer.get().requests()).as("aucun refus n'atteint le modèle").hasSize(1);
    }

    @Test
    @DisplayName("une clé de projet sert la passerelle sans X-Tenant, n'ouvre rien d'autre, et se révoque")
    void aProjectKeyOnlyOpensTheGatewayAndCanBeRevoked() {
        EntityExchangeResult<String> created = call(HttpMethod.POST, "/api/v1/llm/keys", alice(), null, Map.of("project_id", this.project, "name", "continue"));
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        JsonNode key = body(created);
        String token = key.path("key").asText();
        assertThat(token).startsWith("gk1." + TENANT_A + ".");
        assertThat(FullContext.queryString("select secret_hash from s_ai.llm_key where id = '" + key.path("id").asText() + "'"))
                .as("seule l'empreinte est gardée").doesNotContain(token.substring(token.lastIndexOf('.') + 1));

        EntityExchangeResult<String> withKey = call(HttpMethod.POST, CHAT, token, null, chat("bonjour"));
        assertThat(withKey.getStatus().value()).as(withKey.getResponseBody()).isEqualTo(200);
        assertThat(FullContext.queryString("select principal_type || ':' || key_id from s_ai.llm_usage where project_id = '" + this.project + "'"))
                .isEqualTo("llm-key:" + key.path("id").asText());
        EntityExchangeResult<String> models = call(HttpMethod.GET, "/api/v1/llm/v1/models", token, null, null);
        assertThat(models.getStatus().value()).isEqualTo(200);
        assertThat(models.getResponseBody()).contains(FakeLlmServer.CHAT_MODEL).contains(FakeLlmServer.EMBEDDING_MODEL);

        EntityExchangeResult<String> elsewhere = this.client.get().uri("/api/v1/projects").header("Authorization", "Bearer " + token)
                .header("X-Tenant", TENANT_A).exchange().expectBody(String.class).returnResult();
        assertThat(elsewhere.getStatus().value()).as("une clé n'est pas un jeton de l'API").isEqualTo(401);
        EntityExchangeResult<String> otherProject = call(HttpMethod.POST, CHAT, token, "c7-projet-a", chat("bonjour"));
        assertThat(otherProject.getStatus().value()).as("une clé ne paie pas pour un autre projet").isEqualTo(403);

        EntityExchangeResult<String> listedByCarole = call(HttpMethod.GET, "/api/v1/llm/keys?project_id=" + this.project, carole(), null, null);
        assertThat(listedByCarole.getStatus().value()).isEqualTo(403);
        EntityExchangeResult<String> revokedByCarole = call(HttpMethod.DELETE, "/api/v1/llm/keys/" + key.path("id").asText(), carole(), null, null);
        assertThat(revokedByCarole.getStatus().value()).as("anti-oracle : absente pour qui ne la gère pas").isEqualTo(404);

        assertThat(call(HttpMethod.DELETE, "/api/v1/llm/keys/" + key.path("id").asText(), alice(), null, null).getStatus().value()).isEqualTo(204);
        EntityExchangeResult<String> afterRevocation = call(HttpMethod.POST, CHAT, token, null, chat("bonjour"));
        assertThat(afterRevocation.getStatus().value()).as("révoquée : refusée à la requête suivante").isEqualTo(401);
        EntityExchangeResult<String> forged = call(HttpMethod.POST, CHAT, token.substring(0, token.length() - 2) + "xx", null, chat("bonjour"));
        assertThat(forged.getStatus().value()).isEqualTo(401);
    }

    @Test
    @DisplayName("un budget épuisé rend 429 avec Retry-After, sans appeler le modèle")
    void anExhaustedBudgetAnswers429() {
        EntityExchangeResult<String> set = call(HttpMethod.PUT, "/api/v1/llm/budgets/" + this.project, alice(), null, Map.of("token_limit", 40, "period", "day"));
        assertThat(set.getStatus().value()).as(set.getResponseBody()).isEqualTo(200);
        assertThat(body(set).path("token_limit").asLong()).isEqualTo(40);
        assertThat(call(HttpMethod.PUT, "/api/v1/llm/budgets/" + this.project, carole(), null, Map.of("token_limit", 1_000_000)).getStatus().value())
                .as("un membre sans droit ne lève pas son plafond").isEqualTo(403);

        Map<String, Object> small = Map.of("model", FakeLlmServer.CHAT_MODEL, "max_tokens", 10, "messages", List.of(Map.of("role", "user", "content", "court")));
        EntityExchangeResult<String> first = call(HttpMethod.POST, CHAT, alice(), this.project, small);
        assertThat(first.getStatus().value()).as(first.getResponseBody()).isEqualTo(200);
        EntityExchangeResult<String> second = call(HttpMethod.POST, CHAT, alice(), this.project, Map.of("model", FakeLlmServer.CHAT_MODEL, "max_tokens", 30,
                "messages", List.of(Map.of("role", "user", "content", "un peu plus long"))));
        assertThat(second.getStatus().value()).as(second.getResponseBody()).isEqualTo(429);
        assertThat(body(second).path("error").path("code").asText()).isEqualTo("llm_quota_exceeded");
        assertThat(Long.parseLong(second.getResponseHeaders().getFirst("Retry-After"))).isPositive();
        assertThat(FakeLlmServer.get().requests()).as("le second appel n'atteint pas le modèle").hasSize(1);

        JsonNode view = body(call(HttpMethod.GET, "/api/v1/llm/budgets/" + this.project, alice(), null, null));
        assertThat(view.path("consumption").path("used").asLong()).isPositive();
        assertThat(view.path("consumption").path("reserved").asLong()).as("la réservation est rendue après l'appel").isZero();
        assertThat(call(HttpMethod.GET, "/api/v1/llm/budgets/" + this.project, FullContext.userToken(FullContext.REALM_A, "sub-" + this.reader), null, null)
                .getStatus().value()).as("un Project Reader lit le budget de son projet").isEqualTo(200);
    }

    @Test
    @DisplayName("le flux SSE, les vecteurs et la panne de l'amont")
    void streamingEmbeddingsAndUpstreamFailure() {
        EntityExchangeResult<String> stream = call(HttpMethod.POST, CHAT, alice(), this.project,
                Map.of("model", FakeLlmServer.CHAT_MODEL, "stream", true, "messages", List.of(Map.of("role", "user", "content", "raconte"))));
        assertThat(stream.getStatus().value()).isEqualTo(200);
        assertThat(stream.getResponseHeaders().getContentType().isCompatibleWith(MediaType.TEXT_EVENT_STREAM)).isTrue();
        assertThat(stream.getResponseBody()).contains("chat.completion.chunk").contains("[DONE]").contains("\"model\":\"" + FakeLlmServer.CHAT_MODEL + "\"");
        assertThat(FakeLlmServer.get().lastRequest()).containsEntry("stream", true);

        EntityExchangeResult<String> vectors = call(HttpMethod.POST, "/api/v1/llm/v1/embeddings", alice(), this.project,
                Map.of("model", FakeLlmServer.EMBEDDING_MODEL, "input", List.of("premier texte", "second texte")));
        assertThat(vectors.getStatus().value()).as(vectors.getResponseBody()).isEqualTo(200);
        JsonNode data = body(vectors).path("data");
        assertThat(data.size()).isEqualTo(2);
        assertThat(data.get(1).path("embedding").size()).isEqualTo(FakeLlmServer.DIMENSION);

        EntityExchangeResult<String> down = call(HttpMethod.POST, CHAT, alice(), this.project,
                Map.of("model", "panne", "messages", List.of(Map.of("role", "user", "content", "x"))));
        assertThat(down.getStatus().value()).isEqualTo(502);
        assertThat(body(down).path("error").path("code").asText()).isEqualTo("upstream_error");
        assertThat(FullContext.queryString("select count(*) from s_ai.llm_usage where project_id = '" + this.project + "' and status = 502"))
                .as("l'échec est journalisé").isEqualTo("1");
    }

    @Test
    @DisplayName("un locataire déclare ses serveurs et expose un modèle sous son propre alias")
    void aTenantDeclaresProvidersAndAliases() {
        JsonNode providers = body(call(HttpMethod.GET, "/api/v1/llm/providers", alice(), null, null));
        assertThat(providers.toString()).contains("\"id\":\"platform\"");
        assertThat(call(HttpMethod.GET, "/api/v1/llm/providers", carole(), null, null).getStatus().value()).isEqualTo(403);

        EntityExchangeResult<String> created = call(HttpMethod.POST, "/api/v1/llm/providers", alice(), null,
                Map.of("name", "vllm-" + UUID.randomUUID(), "kind", "vllm", "base_url", "http://127.0.0.1:9/v1", "api_key", "cle-amont-de-test"));
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        JsonNode provider = body(created);
        assertThat(provider.path("has_api_key").asBoolean()).isTrue();
        assertThat(created.getResponseBody()).doesNotContain("cle-amont-de-test");
        assertThat(FullContext.queryString("select api_key from s_ai.llm_provider where id = '" + provider.path("id").asText() + "'"))
                .as("scellée par le coffre").startsWith("enc:v2:");
        JsonNode check = body(call(HttpMethod.POST, "/api/v1/llm/providers/" + provider.path("id").asText() + "/check", alice(), null, null));
        assertThat(check.path("reachable").asBoolean()).as("la boucle locale est refusée pour un serveur de locataire").isFalse();

        String alias = "alias-" + UUID.randomUUID().toString().substring(0, 8);
        EntityExchangeResult<String> model = call(HttpMethod.POST, "/api/v1/llm/models", alice(), null,
                Map.of("name", alias, "provider_id", "platform", "upstream_model", FakeLlmServer.CHAT_MODEL));
        assertThat(model.getStatus().value()).as(model.getResponseBody()).isEqualTo(201);
        EntityExchangeResult<String> viaAlias = call(HttpMethod.POST, CHAT, alice(), this.project,
                Map.of("model", alias, "messages", List.of(Map.of("role", "user", "content", "x"))));
        assertThat(viaAlias.getStatus().value()).as(viaAlias.getResponseBody()).isEqualTo(200);
        assertThat(body(viaAlias).path("model").asText()).isEqualTo(alias);
        assertThat(FakeLlmServer.get().lastRequest()).as("l'amont reçoit son nom à lui").containsEntry("model", FakeLlmServer.CHAT_MODEL);
        // L'alias est choisi par le locataire : il ne devient jamais une valeur de tag (une série par locataire).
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

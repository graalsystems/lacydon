package graal.systems.app.compute;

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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Les garde-fous de calcul d'une politique d'agent sur le VRAI {@code graal-api} et une VRAIE PostgreSQL : un jeton
 * machine réel (identité du realm) lance {@code POST /jobs/{id}/runs}, et la politique borne types d'instance et de
 * job, runs simultanés et dépense estimée AVANT toute écriture. Le refus est un 4xx stable au code nommé, écrit au
 * fil des appels de l'agent et au journal d'audit.
 *
 * <p>Limite assumée : ce harnais n'a pas d'ordonnanceur ; un lancement permis échoue PLUS LOIN (cible « admin »),
 * jamais sur un code {@code AGENT_*}. L'échéance imposée est prouvée par {@code AgentComputeManagerTest} (verdict) et
 * {@code RunLaunchGuardTest} (elle devient celle du job du run).</p>
 */
class AgentComputeLimitsContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String PROJECT_A = "c7-projet-a";
    static final MediaType RUN = MediaType.parseMediaType("application/vnd.graal.systems.v1.jobrun+json");

    private final ObjectMapper json = new ObjectMapper();
    private String agent;
    private String infra;
    private final String suffix = UUID.randomUUID().toString().substring(0, 8);

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        this.agent = "cg-agent-" + this.suffix;
        this.infra = "cg-infra-" + this.suffix;
        FullContext.sql(
                "insert into s_system.infrastructure(id, tenant_id, type, location, country, name, description, target, labels, "
                        + "created, updated, allowed_instance_types, metadata, locked) values "
                        + "('" + this.infra + "', '" + TENANT_A + "', 'private', 'eu-west-3', 'FR', 'Infrastructure garde-fous', "
                        + "'garde-fous', '{\"type\":\"admin\"}', '{}', now(), now(), '[]', '{}', false)",
                "insert into s_iam.identity(id, tenant_id, type, name, description, secret, created, updated, labels, metadata, locked) values "
                        + "('" + this.agent + "', '" + TENANT_A + "', 'internal', 'agent de calcul', 'test', 'secret-de-test', now(), now(), '{}', '{}', false)",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', '0000-0000-0000-0001', '" + this.agent + "', 'client', '" + TENANT_A + "', 'tenant', now(), now())");
    }

    @AfterEach
    void forget() {
        FullContext.sql(
                "delete from s_billing.price where id like 'cg-price-" + this.suffix + "%'",
                "delete from s_system.run where job_id like 'cg-job-" + this.suffix + "%'",
                "delete from s_system.job where id like 'cg-job-" + this.suffix + "%'",
                "delete from s_ai.agent_policy where principal_id = '" + this.agent + "'",
                "delete from s_ai.agent_activity where principal_id = '" + this.agent + "'",
                "delete from s_iam.role_assignment where principal_id = '" + this.agent + "'",
                "delete from s_iam.identity where id = '" + this.agent + "'",
                "delete from s_system.infrastructure where id = '" + this.infra + "'");
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, String token, Object body) {
        var spec = this.client.method(method).uri(uri).accept(MediaType.ALL).header("Authorization", "Bearer " + token).header("X-Tenant", TENANT_A);
        return body == null ? spec.exchange().expectBody(String.class).returnResult()
                : spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange().expectBody(String.class).returnResult();
    }

    private JsonNode body(EntityExchangeResult<String> r) {
        return this.json.readTree(r.getResponseBody() == null ? "{}" : r.getResponseBody());
    }

    private String policy(Map<String, Object> computeLimits) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("principal_id", this.agent);
        body.put("compute_limits", computeLimits);
        EntityExchangeResult<String> created = call(HttpMethod.POST, "/api/v1/agent-policies", alice(), body);
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        return body(created).path("id").asString();
    }

    private String job(String id, String type, String instanceType, long timeout) {
        String name = "cg-job-" + this.suffix + "-" + id;
        FullContext.sql("insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                + "('" + name + "', null, 'user', '" + TENANT_A + "', '" + PROJECT_A + "', now(), 'garde-fous', 0, '{}', '{}', "
                + "'" + name + "', '{}', '[]', '[]', '{\"type\":\"" + type + "\",\"instance_type\":\"" + instanceType + "\"}', '[]', null, " + timeout
                + ", now(), 'c7-user-a', false)");
        return name;
    }

    private EntityExchangeResult<String> launch(String jobId) {
        return this.client.post().uri("/api/v1/jobs/" + jobId + "/runs")
                .header("Authorization", "Bearer " + FullContext.clientToken(FullContext.REALM_A, this.agent))
                .header("X-Tenant", TENANT_A).contentType(RUN).accept(MediaType.ALL)
                .bodyValue(Map.of("infrastructure_id", this.infra, "owner", this.agent))
                .exchange().expectBody(String.class).returnResult();
    }

    private String runs(String jobId) {
        return FullContext.queryString("select count(*) from s_system.run where job_id = '" + jobId + "'");
    }

    private void activeRun(String id, String jobId, String status) {
        FullContext.sql("insert into s_system.run(id, tenant_id, project_id, job_id, infrastructure_id, created, description, is_continuous, metadata, "
                + "name, owner, status, updated, parameters) values "
                + "('" + id + "', '" + TENANT_A + "', '" + PROJECT_A + "', '" + jobId + "', '" + this.infra + "', now(), 'garde-fous', false, '{}', "
                + "'" + id + "', '" + this.agent + "', '" + status + "', now(), '[]')");
    }

    @Test
    @DisplayName("la politique porte ses garde-fous : écrits et relus par l'API, champ inconnu refusé (400), absents = null, vidables")
    void policyRoundTrip() {
        String id = policy(Map.of("allowed_instance_types", List.of("Standard_Development_*"), "max_run_duration_seconds", 900,
                "max_concurrent_runs", 2, "max_run_cost", 1.5, "max_daily_cost", 20));
        JsonNode read = body(call(HttpMethod.GET, "/api/v1/agent-policies/" + id, alice(), null)).path("compute_limits");
        assertThat(read.path("allowed_instance_types").get(0).asString()).isEqualTo("Standard_Development_*");
        assertThat(read.path("max_run_duration_seconds").asLong()).isEqualTo(900);
        assertThat(read.path("max_concurrent_runs").asInt()).isEqualTo(2);
        assertThat(read.path("max_run_cost").asDouble()).isEqualTo(1.5);
        assertThat(read.path("max_daily_cost").asDouble()).isEqualTo(20);
        assertThat(read.path("allowed_job_types").isNull()).isTrue();

        // Un PUT sans compute_limits ne les touche pas ; avec null, il les retire.
        assertThat(call(HttpMethod.PUT, "/api/v1/agent-policies/" + id, alice(), Map.of("max_requests_per_hour", 50)).getStatus().value()).isEqualTo(200);
        assertThat(body(call(HttpMethod.GET, "/api/v1/agent-policies/" + id, alice(), null)).path("compute_limits").path("max_concurrent_runs").asInt()).isEqualTo(2);
        Map<String, Object> clear = new java.util.HashMap<>();
        clear.put("compute_limits", null);
        assertThat(call(HttpMethod.PUT, "/api/v1/agent-policies/" + id, alice(), clear).getStatus().value()).isEqualTo(200);
        assertThat(body(call(HttpMethod.GET, "/api/v1/agent-policies/" + id, alice(), null)).path("compute_limits").isNull()).isTrue();

        EntityExchangeResult<String> typo = call(HttpMethod.PUT, "/api/v1/agent-policies/" + id, alice(), Map.of("compute_limits", Map.of("allowed_instances", List.of("x"))));
        assertThat(typo.getStatus().value()).isEqualTo(400);
        assertThat(typo.getResponseBody()).contains("WRONG_TYPE_PARAMETER").contains("allowed_instances");
        EntityExchangeResult<String> tooShort = call(HttpMethod.PUT, "/api/v1/agent-policies/" + id, alice(), Map.of("compute_limits", Map.of("max_run_duration_seconds", 5)));
        assertThat(tooShort.getStatus().value()).isEqualTo(400);
    }

    @Test
    @DisplayName("type d'instance hors liste : 403 AGENT_INSTANCE_TYPE_NOT_ALLOWED, aucun run écrit, refus au fil des appels et au journal d'audit")
    void instanceTypeRefusedBeforeAnyWrite() {
        policy(Map.of("allowed_instance_types", List.of("Standard_Development_D1_v1")));
        String refused = job("gros", "bash", "Standard_General_G3_v1", 3600);

        EntityExchangeResult<String> result = launch(refused);

        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(403);
        assertThat(result.getResponseBody()).contains("AGENT_INSTANCE_TYPE_NOT_ALLOWED").contains("Standard_General_G3_v1");
        assertThat(runs(refused)).isEqualTo("0");
        JsonNode feed = body(call(HttpMethod.GET, "/api/v1/agent-activity?principal_id=" + this.agent, alice(), null));
        assertThat(feed.toString()).contains("\"outcome\":\"denied\"").contains("AGENT_INSTANCE_TYPE_NOT_ALLOWED");
        assertThat(FullContext.queryString("select result || ' ' || http_status from s_iam.audit_action where principal_id = '" + this.agent
                + "' and path like '%/runs' order by created desc limit 1")).isEqualTo("DENIED 403");

        // Dans la liste : jamais refusé par un garde-fou (il échoue plus loin, faute d'ordonnanceur dans ce harnais).
        EntityExchangeResult<String> allowed = launch(job("petit", "bash", "Standard_Development_D1_v1", 3600));
        assertThat(allowed.getResponseBody()).doesNotContain("AGENT_");
    }

    @Test
    @DisplayName("type de job hors liste : 403 AGENT_JOB_TYPE_NOT_ALLOWED")
    void jobTypeRefused() {
        policy(Map.of("allowed_job_types", List.of("python")));
        EntityExchangeResult<String> result = launch(job("bash", "bash", "Standard_Development_D1_v1", 3600));
        assertThat(result.getStatus().value()).isEqualTo(403);
        assertThat(result.getResponseBody()).contains("AGENT_JOB_TYPE_NOT_ALLOWED").contains("bash");
    }

    @Test
    @DisplayName("runs simultanés : au plafond 429 AGENT_CONCURRENT_RUNS_EXCEEDED avec Retry-After ; un run fini libère la place")
    void concurrentRunsCap() {
        policy(Map.of("max_concurrent_runs", 2));
        String job = job("conc", "bash", "Standard_Development_D1_v1", 3600);
        activeRun("cg-run-" + this.suffix + "-1", job, "running");
        activeRun("cg-run-" + this.suffix + "-2", job, "pending");

        EntityExchangeResult<String> result = launch(job);
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(429);
        assertThat(result.getResponseHeaders().getFirst("Retry-After")).isEqualTo("60");
        assertThat(result.getResponseBody()).contains("AGENT_CONCURRENT_RUNS_EXCEEDED").contains("2 at a time");
        assertThat(runs(job)).isEqualTo("2");

        FullContext.sql("update s_system.run set status = 'complete' where id = 'cg-run-" + this.suffix + "-1'");
        assertThat(launch(job).getResponseBody()).doesNotContain("AGENT_");
    }

    @Test
    @DisplayName("plafond de dépense : refusé sans prix (AGENT_RUN_COST_UNKNOWN), refusé au-dessus (AGENT_RUN_COST_EXCEEDED), permis dessous ; la durée maximale rend un run cher bornable")
    void costCaps() {
        policy(Map.of("max_run_cost", 5));
        String type = "Standard_Development_D1_v1";
        String job = job("cout", "bash", type, 3600);

        EntityExchangeResult<String> unknown = launch(job);
        assertThat(unknown.getStatus().value()).isEqualTo(403);
        assertThat(unknown.getResponseBody()).contains("AGENT_RUN_COST_UNKNOWN").contains(type);

        // 43 200 EUR par mois = 1 EUR par minute et par instance : 60 minutes = 60 EUR > 5.
        FullContext.sql("insert into s_billing.price(id, product_type, product_reference, amount, currency, created) values "
                + "('cg-price-" + this.suffix + "', 'INSTANCE', '" + type + "', 43200, 'EUR', now())");
        EntityExchangeResult<String> exceeded = launch(job);
        assertThat(exceeded.getStatus().value()).as("reponse : %s", exceeded.getResponseBody()).isEqualTo(403);
        assertThat(exceeded.getResponseBody()).contains("AGENT_RUN_COST_EXCEEDED").contains("up to 60 EUR").contains("3600 s");
        assertThat(runs(job)).isEqualTo("0");

        // Le même job, borné à 3 minutes par la politique (3 EUR), passe le plafond.
        FullContext.sql("update s_ai.agent_policy set compute_limits = '{\"maxRunCost\":5,\"maxRunDurationSeconds\":180}' where principal_id = '" + this.agent + "'");
        assertThat(launch(job).getResponseBody()).doesNotContain("AGENT_");
    }

    @Test
    @DisplayName("dépense du jour : les runs des dernières 24 h comptent ; au-dessus 429 AGENT_DAILY_COST_EXCEEDED")
    void dailyCostCap() {
        String type = "Standard_Development_D1_v1";
        FullContext.sql("insert into s_billing.price(id, product_type, product_reference, amount, currency, created) values "
                + "('cg-price-" + this.suffix + "', 'INSTANCE', '" + type + "', 43200, 'EUR', now())");
        policy(Map.of("max_daily_cost", 100));
        String job = job("jour", "bash", type, 3600);
        // Un run en cours (échéance 60 min = 60 EUR) + le nouveau (60 EUR) = 120 EUR > 100.
        activeRun("cg-run-" + this.suffix + "-d", job, "running");

        EntityExchangeResult<String> result = launch(job);
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(429);
        assertThat(result.getResponseBody()).contains("AGENT_DAILY_COST_EXCEEDED").contains("100 EUR per 24 hours");

        FullContext.sql("update s_system.run set status = 'complete', updated = created where id = 'cg-run-" + this.suffix + "-d'");
        assertThat(launch(job).getResponseBody()).doesNotContain("AGENT_");
    }

    @Test
    @DisplayName("sans garde-fous : la politique d'avant se comporte comme avant (le lancement n'est refusé par aucun AGENT_*)")
    void withoutLimitsNothingChanges() {
        EntityExchangeResult<String> created = call(HttpMethod.POST, "/api/v1/agent-policies", alice(), Map.of("principal_id", this.agent));
        assertThat(created.getStatus().value()).isEqualTo(201);
        assertThat(body(created).path("compute_limits").isNull()).isTrue();
        assertThat(launch(job("libre", "bash", "Standard_General_G3_v1", 3600)).getResponseBody()).doesNotContain("AGENT_");
    }
}

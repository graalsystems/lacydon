package graal.systems.app.quota;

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
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Décision D6 (2026-10-27) sur le <strong>vrai</strong> contexte : un plafond par locataire pour la SOMME de ses runs
 * en cours, 8 vCPU / 16 Gio par défaut (réglage {@code graal.quotas.runs.*}, le chart {@code api.runQuotas}), ajustable
 * par l'administrateur de la PLATEFORME seul ({@code PUT/DELETE /tenants/{tenantId}/quotas/{key}}).
 *
 * <p>Chaque cas tourne dans un locataire JETABLE (identifiant tiré au hasard, son realm, son administrateur) : la
 * base est partagée par les tests de contexte, et un administrateur du locataire {@code graal-admin} serait de toute
 * façon administrateur de la plateforme (mémoire « graal-admin = admin plateforme »). Témoin du rôle :
 * {@code GET /tenants} (plateforme seule) refusé au même jeton.</p>
 *
 * <p>Les runs « en cours » sont écrits en SQL : dans le harnais, aucune infrastructure ne sait ordonnancer, un
 * lancement accepté par les quotas échoue plus loin et ne laisse aucun run.</p>
 */
class RunQuotaDefaultContextTest extends FullContextTest {

    static final MediaType QUOTA = MediaType.parseMediaType("application/vnd.graal.systems.v1.quota+json");
    static final MediaType RUN = MediaType.parseMediaType("application/vnd.graal.systems.v1.jobrun+json");
    /** 4 vCPU, 4 Gio : à la taille maximale d'UN run (job.cpu.max 4, job.memory.max 10). */
    static final String FOUR_VCPU = "Standard_Compute_C2_v1";
    /** 2 vCPU, 8 Gio. */
    static final String EIGHT_GIB = "Standard_General_G1_v1";

    final ObjectMapper json = new ObjectMapper();
    String tenant;
    String admin;
    String platform;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        this.tenant = "d6-" + suffix;
        String realm = "d6-realm-" + suffix;
        FullContext.sql(
                "insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) values "
                        + "('" + this.tenant + "', 'standard', 'Locataire D6', '" + realm + "', 'free', 'd6@graal.test', 'D6', '{}', now(), now())",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('" + this.tenant + "-admin', '" + this.tenant + "', 'sub-" + this.tenant + "', 'admin-d6', '***', 'admin-d6@graal.test', false, now(), now())",
                // Tenant Administrator (CommonRoles.TENANT_ADMINISTRATOR) de SON locataire.
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('" + this.tenant + "-ra', '" + this.tenant + "', '0000-0000-0000-0001', '" + this.tenant + "-admin', 'user', '" + this.tenant + "', 'tenant', now(), now())",
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + this.tenant + "-projet', '" + this.tenant + "', 'Projet D6', 'D6', 'user', now(), now(), false, false, '#0d0d0d', '" + this.tenant + "-admin')",
                "insert into s_system.infrastructure(id, tenant_id, type, location, country, name, description, target, labels, "
                        + "created, updated, allowed_instance_types, metadata, locked) values "
                        + "('" + this.tenant + "-infra', '" + this.tenant + "', 'private', 'eu-west-3', 'FR', 'Infrastructure D6', "
                        + "'D6', '{\"type\":\"admin\"}', '{}', now(), now(), '[]', '{}', false)");
        this.admin = FullContext.userToken(realm, "sub-" + this.tenant);
        this.platform = FullContext.platformAdminToken();
    }

    @AfterEach
    void clean() {
        String t = "'" + this.tenant + "'";
        FullContext.sql(
                "delete from s_system.quota where tenant_id = " + t,
                "delete from s_system.run where tenant_id = " + t,
                "delete from s_system.job where tenant_id = " + t,
                "delete from s_system.infrastructure where tenant_id = " + t,
                "delete from s_system.project where tenant_id = " + t,
                "delete from s_iam.role_assignment where tenant_id = " + t,
                "delete from s_iam.\"user\" where tenant_id = " + t,
                "delete from s_tenant.tenant where id = " + t);
    }

    @Test
    @DisplayName("défaut : GET /quotas dit 8 vCPU et 16 Gio (portée default), et un run au-delà de 8 vCPU → 400 QUOTA_EXCEEDED nommé, rien d'écrit")
    void theDefaultCpuCeilingIsEightVcpu() throws Exception {
        JsonNode cpu = quota(tenantQuotas(), "runs.cpu.max");
        assertThat(cpu.path("limit").asInt()).isEqualTo(8);
        assertThat(cpu.path("scope").asString()).isEqualTo("default");
        assertThat(quota(tenantQuotas(), "runs.memory.max").path("limit").asInt()).isEqualTo(16);

        running(FOUR_VCPU);
        running(FOUR_VCPU);
        String job = createJob(FOUR_VCPU);

        EntityExchangeResult<String> result = launch(job);

        assertThat(result.getStatus().value()).as("réponse : %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("QUOTA_EXCEEDED").contains("runs.cpu.max")
                .contains("Maximum allowed: 8").contains("Current in use: 8").contains("Additional requested: 4");
        assertThat(runsOf(job)).isEqualTo("0");
        // GET /quotas montre l'usage contre ce plafond : la jauge de la console.
        assertThat(quota(tenantQuotas(), "runs.cpu.max").path("current").asInt()).isEqualTo(8);
    }

    @Test
    @DisplayName("défaut : au-delà de 16 Gio en cours (2 vCPU, mais 8 Gio de plus) → 400 QUOTA_EXCEEDED runs.memory.max")
    void theDefaultMemoryCeilingIsSixteenGib() {
        running(EIGHT_GIB);
        running(EIGHT_GIB);
        String job = createJob(EIGHT_GIB);

        EntityExchangeResult<String> result = launch(job);

        assertThat(result.getStatus().value()).as("réponse : %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("QUOTA_EXCEEDED").contains("runs.memory.max").contains("Maximum allowed: 16");
        assertThat(runsOf(job)).isEqualTo("0");
    }

    @Test
    @DisplayName("sous le défaut (4 vCPU en cours + 4 demandés = 8) : le lancement n'est pas refusé par les quotas")
    void atTheCeilingTheRunIsNotRefused() {
        running(FOUR_VCPU);
        String job = createJob(FOUR_VCPU);

        EntityExchangeResult<String> result = launch(job);

        assertThat(result.getResponseBody()).as("réponse : %s", result.getResponseBody()).doesNotContain("QUOTA_EXCEEDED");
    }

    @Test
    @DisplayName("l'administrateur de la plateforme relève le plafond du locataire : pris en compte au run suivant ; DELETE le rend au défaut")
    void thePlatformAdministratorOverridesTheCeiling() throws Exception {
        running(FOUR_VCPU);
        running(FOUR_VCPU);
        String job = createJob(FOUR_VCPU);
        assertThat(launch(job).getStatus().value()).isEqualTo(400);

        EntityExchangeResult<String> set = put("runs.cpu.max", "{\"limit\":12}", this.platform, FullContext.ADMIN_TENANT);
        assertThat(set.getStatus().value()).as("réponse : %s", set.getResponseBody()).isEqualTo(200);
        JsonNode written = this.json.readTree(set.getResponseBody());
        assertThat(written.path("limit").asInt()).isEqualTo(12);
        assertThat(written.path("scope").asString()).isEqualTo("tenant");
        assertThat(written.path("current").asInt()).isEqualTo(8);

        EntityExchangeResult<String> next = launch(job);
        assertThat(next.getResponseBody()).as("réponse : %s", next.getResponseBody()).doesNotContain("QUOTA_EXCEEDED");
        // Le locataire le lit dans son propre GET /quotas, et la plateforme dans GET /tenants/{id}/quotas.
        assertThat(quota(tenantQuotas(), "runs.cpu.max").path("limit").asInt()).isEqualTo(12);
        EntityExchangeResult<String> seen = exchange(HttpMethod.GET, "/api/v1/tenants/" + this.tenant + "/quotas", null,
                this.platform, FullContext.ADMIN_TENANT);
        assertThat(seen.getStatus().value()).isEqualTo(200);
        assertThat(quota(seen.getResponseBody(), "runs.cpu.max").path("limit").asInt()).isEqualTo(12);
        assertThat(quota(seen.getResponseBody(), "runs.memory.max").path("limit").asInt()).isEqualTo(16);

        EntityExchangeResult<String> removed = exchange(HttpMethod.DELETE, "/api/v1/tenants/" + this.tenant + "/quotas/runs.cpu.max",
                null, this.platform, FullContext.ADMIN_TENANT);
        assertThat(removed.getStatus().value()).as("réponse : %s", removed.getResponseBody()).isEqualTo(204);
        assertThat(quota(tenantQuotas(), "runs.cpu.max").path("limit").asInt()).isEqualTo(8);
        EntityExchangeResult<String> again = launch(job);
        assertThat(again.getStatus().value()).isEqualTo(400);
        assertThat(again.getResponseBody()).contains("Maximum allowed: 8");

        EntityExchangeResult<String> twice = exchange(HttpMethod.DELETE, "/api/v1/tenants/" + this.tenant + "/quotas/runs.cpu.max",
                null, this.platform, FullContext.ADMIN_TENANT);
        assertThat(twice.getStatus().value()).isEqualTo(404);
        assertThat(twice.getResponseBody()).contains("QUOTA_NOT_FOUND");
    }

    @Test
    @DisplayName("l'administrateur du LOCATAIRE ne règle pas son plafond (ni celui d'un autre) : 403, rien d'écrit ; témoin /tenants → 403")
    void theTenantAdministratorCannotRaiseItsOwnCeiling() {
        assertThat(exchange(HttpMethod.GET, "/api/v1/tenants", null, this.admin, this.tenant).getStatus().value())
                .as("témoin : l'administrateur du locataire n'est pas administrateur de la plateforme").isEqualTo(403);

        assertThat(put("runs.cpu.max", "{\"limit\":1000}", this.admin, this.tenant).getStatus().value()).isEqualTo(403);
        assertThat(exchange(HttpMethod.GET, "/api/v1/tenants/" + this.tenant + "/quotas", null, this.admin, this.tenant)
                .getStatus().value()).isEqualTo(403);
        assertThat(exchange(HttpMethod.DELETE, "/api/v1/tenants/" + this.tenant + "/quotas/runs.cpu.max", null, this.admin,
                this.tenant).getStatus().value()).isEqualTo(403);
        // Ni sur un autre locataire, ni par un administrateur d'un autre locataire.
        String alice = FullContext.userToken(FullContext.REALM_A, "sub-a");
        EntityExchangeResult<String> other = exchange(HttpMethod.PUT, "/api/v1/tenants/" + this.tenant + "/quotas/runs.cpu.max",
                "{\"limit\":1000}", alice, FullContext.TENANT_A);
        assertThat(other.getStatus().value()).as("réponse : %s", other.getResponseBody()).isEqualTo(403);

        assertThat(FullContext.queryString("select count(*) from s_system.quota where tenant_id = '" + this.tenant + "'"))
                .isEqualTo("0");
        assertThat(quota(tenantQuotas(), "runs.cpu.max").path("limit").asInt()).isEqualTo(8);
        // Anonyme : 401.
        assertThat(this.client.put().uri("/api/v1/tenants/" + this.tenant + "/quotas/runs.cpu.max").header("X-Tenant", this.tenant)
                .contentType(QUOTA).accept(QUOTA).bodyValue("{\"limit\":1000}").exchange()
                .returnResult(String.class).getStatus().value()).isEqualTo(401);
    }

    @Test
    @DisplayName("refus nommés, jamais 500 : limite absente, négative, décimale ou texte → 400 QUOTA_INVALID ; clé ou locataire inconnus → 404")
    void namedRefusalsNeverAServerError() {
        for (String body : List.of("{}", "{\"limit\":-1}", "{\"limit\":12.5}", "{\"limit\":\"12\"}", "{\"limit\":1000001}", "[1]", "pas du json")) {
            EntityExchangeResult<String> r = put("runs.cpu.max", body, this.platform, FullContext.ADMIN_TENANT);
            assertThat(r.getStatus().value()).as("corps %s → %s", body, r.getResponseBody()).isEqualTo(400);
            assertThat(r.getResponseBody()).as("corps %s", body).contains("QUOTA_INVALID");
        }
        EntityExchangeResult<String> unknownKey = put("pas.une.cle", "{\"limit\":3}", this.platform, FullContext.ADMIN_TENANT);
        assertThat(unknownKey.getStatus().value()).isEqualTo(404);
        assertThat(unknownKey.getResponseBody()).contains("QUOTA_NOT_FOUND");
        EntityExchangeResult<String> unknownTenant = exchange(HttpMethod.PUT, "/api/v1/tenants/d6-inexistant-" + UUID.randomUUID()
                + "/quotas/runs.cpu.max", "{\"limit\":3}", this.platform, FullContext.ADMIN_TENANT);
        assertThat(unknownTenant.getStatus().value()).isEqualTo(404);
        assertThat(unknownTenant.getResponseBody()).contains("TENANT_NOT_FOUND");
        // Un zéro est une limite : plus aucun run sur une infrastructure.
        assertThat(put("runs.cpu.max", "{\"limit\":0}", this.platform, FullContext.ADMIN_TENANT).getStatus().value()).isEqualTo(200);
        EntityExchangeResult<String> refused = launch(createJob(FOUR_VCPU));
        assertThat(refused.getStatus().value()).isEqualTo(400);
        assertThat(refused.getResponseBody()).contains("QUOTA_EXCEEDED").contains("Maximum allowed: 0");
        assertThat(FullContext.queryString("select count(*) from s_system.quota where tenant_id = '" + this.tenant + "'"))
                .isEqualTo("1");
    }

    @Test
    @DisplayName("huit PUT simultanés sur la même clé : une seule ligne de portée tenant, l'une des valeurs envoyées")
    void concurrentWritesLeaveOneRow() {
        List<Integer> statuses = Flux.range(1, 8)
                .parallel(8).runOn(Schedulers.boundedElastic())
                .map(i -> put("runs.memory.max", "{\"limit\":" + (20 + i) + "}", this.platform, FullContext.ADMIN_TENANT).getStatus().value())
                .sequential().collectList().block();

        assertThat(statuses).containsOnly(200);
        assertThat(FullContext.queryString("select count(*) from s_system.quota where tenant_id = '" + this.tenant
                + "' and key = 'runs.memory.max' and scope = 'tenant'")).isEqualTo("1");
        assertThat(Integer.parseInt(FullContext.queryString("select \"limit\" from s_system.quota where tenant_id = '" + this.tenant
                + "' and key = 'runs.memory.max'"))).isBetween(21, 28);
    }

    // --- outillage -----------------------------------------------------------------------------

    private EntityExchangeResult<String> put(String key, String body, String token, String xTenant) {
        return exchange(HttpMethod.PUT, "/api/v1/tenants/" + this.tenant + "/quotas/" + key, body, token, xTenant);
    }

    private EntityExchangeResult<String> exchange(HttpMethod method, String uri, String body, String token, String xTenant) {
        var spec = this.client.method(method).uri(uri)
                .header("Authorization", "Bearer " + token)
                .header("X-Tenant", xTenant)
                .accept(QUOTA, MediaType.parseMediaType("application/vnd.graal.systems.v1.tenant+json"), MediaType.ALL);
        var exchange = body == null ? spec.exchange() : spec.contentType(QUOTA).bodyValue(body).exchange();
        return exchange.expectBody(String.class).returnResult();
    }

    private String tenantQuotas() {
        EntityExchangeResult<String> result = exchange(HttpMethod.GET, "/api/v1/quotas", null, this.admin, this.tenant);
        assertThat(result.getStatus().value()).as("réponse : %s", result.getResponseBody()).isEqualTo(200);
        return result.getResponseBody();
    }

    private JsonNode quota(String body, String key) {
        for (JsonNode quota : this.json.readTree(body)) {
            if (key.equals(quota.path("key").asString())) {
                return quota;
            }
        }
        throw new AssertionError("quota " + key + " absent de " + body);
    }

    /** Un run EN COURS du locataire sur son infrastructure, de la taille de {@code instanceType}. */
    private void running(String instanceType) {
        String job = createJob(instanceType);
        FullContext.sql("insert into s_system.run(id, tenant_id, project_id, job_id, infrastructure_id, device_id, created, description, "
                + "is_continuous, metadata, name, owner, status, parameters, updated) values "
                + "('d6-run-" + UUID.randomUUID() + "', '" + this.tenant + "', '" + this.tenant + "-projet', '" + job + "', '"
                + this.tenant + "-infra', null, now(), 'en cours', false, '{}', 'en cours', '" + this.tenant + "-admin', 'running', '[]', now())");
    }

    private String createJob(String instanceType) {
        String id = "d6-job-" + UUID.randomUUID();
        FullContext.sql("insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                + "('" + id + "', null, 'user', '" + this.tenant + "', '" + this.tenant + "-projet', now(), 'D6', 0, '{}', '{}', "
                + "'" + id + "', '{}', '[]', '[]', '{\"type\":\"bash\",\"instance_type\":\"" + instanceType + "\"}', '[]', null, 0, now(), '"
                + this.tenant + "-admin', false)");
        return id;
    }

    private EntityExchangeResult<String> launch(String jobId) {
        return this.client.post().uri("/api/v1/jobs/" + jobId + "/runs")
                .header("Authorization", "Bearer " + this.admin)
                .header("X-Tenant", this.tenant)
                .contentType(RUN)
                .accept(MediaType.ALL)
                .bodyValue(Map.of("infrastructure_id", this.tenant + "-infra"))
                .exchange()
                .expectBody(String.class)
                .returnResult();
    }

    private static String runsOf(String jobId) {
        return FullContext.queryString("select count(*) from s_system.run where job_id = '" + jobId + "'");
    }
}

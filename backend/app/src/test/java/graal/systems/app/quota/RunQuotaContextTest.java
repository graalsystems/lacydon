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
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SEC-12 (2026-10-06) sur le <strong>vrai</strong> contexte : {@code POST /jobs/{id}/runs} passe par
 * {@code QuotaEnforcerJobEnricher} avant d'écrire le run et avant tout objet Kubernetes. Défauts de
 * plateforme lus en base (Liquibase, contexte {@code graal}) ; une ligne de portée {@code tenant} les
 * resserre pour le locataire A.
 */
class RunQuotaContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String PROJECT_A = "c7-projet-a";
    /** Cible « admin » : aucun watcher ne la surveille, aucun cluster n'est joint (voir FullContext). */
    static final String INFRA_A = "rq-infra-a";
    static final MediaType RUN = MediaType.parseMediaType("application/vnd.graal.systems.v1.jobrun+json");

    String admin;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql("insert into s_system.infrastructure(id, tenant_id, type, location, country, name, description, target, labels, "
                + "created, updated, allowed_instance_types, metadata, locked) values "
                + "('" + INFRA_A + "', '" + TENANT_A + "', 'private', 'eu-west-3', 'FR', 'Infrastructure quotas', "
                + "'SEC-12', '{\"type\":\"admin\"}', '{}', now(), now(), '[]', '{}', false) on conflict do nothing");
        this.admin = FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    @AfterEach
    void clean() {
        FullContext.sql(
                "delete from s_system.quota where id like 'rq-%'",
                "delete from s_system.run where job_id like 'rq-job-%'",
                "delete from s_system.job where id like 'rq-job-%'",
                // La base est partagée par les tests de contexte : une infrastructure de A laissée là
                // ferait passer le ménage des jobs de A (suppression) par une cible « admin » → 500.
                "delete from s_system.infrastructure where id = '" + INFRA_A + "'");
    }

    @Test
    @DisplayName("les défauts de plateforme sont seedés : job.cpu.max, job.memory.max, run.max.parallel, runs.cpu.max, runs.memory.max")
    void platformDefaultsAreSeeded() {
        assertThat(FullContext.queryString("select count(distinct key) from s_system.quota where scope = 'default' and key in "
                + "('job.cpu.max', 'job.memory.max', 'run.max.parallel', 'runs.cpu.max', 'runs.memory.max')")).isEqualTo("5");
    }

    @Test
    @DisplayName("un run plus gros que job.cpu.max (défaut 4 vCPU) → 400 QUOTA_EXCEEDED, aucun run écrit")
    void aRunLargerThanTheDefaultIsRefused() {
        String job = createJob("Standard_General_G3_v1"); // 8 vCPU

        EntityExchangeResult<String> result = launch(job);

        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("QUOTA_EXCEEDED").contains("job.cpu.max");
        assertThat(runsOf(job)).isEqualTo("0");
    }

    @Test
    @DisplayName("run.max.parallel = 1 pour le locataire et un run en cours → 400 QUOTA_EXCEEDED, aucun run écrit")
    void theTenantParallelQuotaIsApplied() {
        FullContext.sql("insert into s_system.quota(id, tenant_id, key, level, scope, name, description, sku, \"limit\") values "
                + "('rq-parallel-a', '" + TENANT_A + "', 'run.max.parallel', 'job', 'tenant', 'Parallel runs', 'SEC-12', null, 1)");
        String running = createJob("Standard_Development_D1_v1");
        FullContext.sql("insert into s_system.run(id, tenant_id, project_id, job_id, infrastructure_id, device_id, created, description, "
                + "is_continuous, metadata, name, owner, status, parameters, updated) values "
                + "('rq-run-" + UUID.randomUUID() + "', '" + TENANT_A + "', '" + PROJECT_A + "', '" + running + "', '" + INFRA_A + "', null, "
                + "now(), 'en cours', false, '{}', 'en cours', 'c7-user-a', 'running', '[]', now())");
        String job = createJob("Standard_Development_D1_v1");

        EntityExchangeResult<String> result = launch(job);

        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("QUOTA_EXCEEDED").contains("run.max.parallel");
        assertThat(runsOf(job)).isEqualTo("0");
    }

    @Test
    @DisplayName("GET /quotas : run.max.parallel et runs.cpu.max rendent l'usage courant (un run en cours), pas le compteur")
    void theQuotaScreenShowsTheCurrentUsage() {
        // La base est partagée par les tests de contexte : le locataire A porte déjà des runs et des
        // espaces d'autres tests. On mesure l'ÉCART dû à un run en cours, pas une valeur absolue.
        String before = quotas();
        String running = createJob("Standard_General_G1_v1"); // 2 vCPU, 8 Gio
        FullContext.sql("insert into s_system.run(id, tenant_id, project_id, job_id, infrastructure_id, device_id, created, description, "
                + "is_continuous, metadata, name, owner, status, parameters, updated) values "
                + "('rq-run-" + UUID.randomUUID() + "', '" + TENANT_A + "', '" + PROJECT_A + "', '" + running + "', '" + INFRA_A + "', null, "
                + "now(), 'en cours', false, '{}', 'en cours', 'c7-user-a', 'running', '[]', now())");
        String after = quotas();

        assertThat(current(after, "run.max.parallel") - current(before, "run.max.parallel")).isEqualTo(1);
        assertThat(current(after, "runs.cpu.max") - current(before, "runs.cpu.max")).isEqualTo(2);
        assertThat(current(after, "runs.memory.max") - current(before, "runs.memory.max")).isEqualTo(8);
    }

    private String quotas() {
        EntityExchangeResult<String> result = this.client.get().uri("/api/v1/quotas")
                .header("Authorization", "Bearer " + this.admin)
                .header("X-Tenant", TENANT_A)
                .accept(MediaType.parseMediaType("application/vnd.graal.systems.v1.quota+json"))
                .exchange()
                .expectBody(String.class)
                .returnResult();
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(200);
        return result.getResponseBody();
    }

    /** {@code current} de l'objet du tableau dont {@code key} vaut {@code key}. */
    private static int current(String body, String key) {
        tools.jackson.databind.JsonNode quotas = new tools.jackson.databind.ObjectMapper().readTree(body);
        for (tools.jackson.databind.JsonNode quota : quotas) {
            if (key.equals(quota.path("key").asString())) {
                return quota.path("current").asInt();
            }
        }
        throw new AssertionError("quota " + key + " absent de " + body);
    }

    @Test
    @DisplayName("sous les quotas : le lancement n'est pas refusé par les quotas")
    void underTheQuotasTheRunIsNotRefusedByQuotas() {
        // Les espaces laissés par d'autres tests sur A comptent dans la somme : on la relève pour A.
        FullContext.sql("insert into s_system.quota(id, tenant_id, key, level, scope, name, description, sku, \"limit\") values "
                + "('rq-cpu-a', '" + TENANT_A + "', 'runs.cpu.max', 'tenant', 'tenant', 'CPU', 'SEC-12', null, 100000), "
                + "('rq-memory-a', '" + TENANT_A + "', 'runs.memory.max', 'tenant', 'tenant', 'Memory', 'SEC-12', null, 100000)");
        String job = createJob("Standard_Development_D1_v1");

        EntityExchangeResult<String> result = launch(job);

        // La cible « admin » ne sait pas ordonnancer : le lancement échoue PLUS LOIN, pas sur un quota.
        assertThat(result.getResponseBody()).as("reponse : %s", result.getResponseBody()).doesNotContain("QUOTA_EXCEEDED");
    }

    // --- outillage -----------------------------------------------------------------------------

    /** En SQL : la création par l'API n'est pas le sujet. */
    private static String createJob(String instanceType) {
        String id = "rq-job-" + UUID.randomUUID();
        FullContext.sql("insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                + "('" + id + "', null, 'user', '" + TENANT_A + "', '" + PROJECT_A + "', now(), 'quotas', 0, '{}', '{}', "
                + "'" + id + "', '{}', '[]', '[]', '{\"type\":\"bash\",\"instance_type\":\"" + instanceType + "\"}', '[]', null, 0, now(), 'c7-user-a', false)");
        return id;
    }

    private EntityExchangeResult<String> launch(String jobId) {
        return this.client.post().uri("/api/v1/jobs/" + jobId + "/runs")
                .header("Authorization", "Bearer " + this.admin)
                .header("X-Tenant", TENANT_A)
                .contentType(RUN)
                .accept(MediaType.ALL)
                .bodyValue(Map.of("infrastructure_id", INFRA_A))
                .exchange()
                .expectBody(String.class)
                .returnResult();
    }

    private static String runsOf(String jobId) {
        return FullContext.queryString("select count(*) from s_system.run where job_id = '" + jobId + "'");
    }
}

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
 * SEC-12 (2026-10-06) on the <strong>real</strong> context: {@code POST /jobs/{id}/runs} goes through
 * {@code QuotaEnforcerJobEnricher} before writing the run and before any Kubernetes object. Platform
 * defaults read from the database (Liquibase, context {@code graal}); a row of scope {@code tenant} tightens
 * them for tenant A.
 */
class RunQuotaContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String PROJECT_A = "c7-project-a";
    /** "admin" target: no watcher watches it, no cluster is reached (see FullContext). */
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
                // The database is shared by the context tests: an infrastructure of A left there
                // would make the cleanup of A's jobs (deletion) go through an "admin" target → 500.
                "delete from s_system.infrastructure where id = '" + INFRA_A + "'");
    }

    @Test
    @DisplayName("the platform defaults are seeded: job.cpu.max, job.memory.max, run.max.parallel, runs.cpu.max, runs.memory.max")
    void platformDefaultsAreSeeded() {
        assertThat(FullContext.queryString("select count(distinct key) from s_system.quota where scope = 'default' and key in "
                + "('job.cpu.max', 'job.memory.max', 'run.max.parallel', 'runs.cpu.max', 'runs.memory.max')")).isEqualTo("5");
    }

    @Test
    @DisplayName("a run larger than job.cpu.max (default 4 vCPU) → 400 QUOTA_EXCEEDED, no run written")
    void aRunLargerThanTheDefaultIsRefused() {
        String job = createJob("Standard_General_G3_v1"); // 8 vCPU

        EntityExchangeResult<String> result = launch(job);

        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("QUOTA_EXCEEDED").contains("job.cpu.max");
        assertThat(runsOf(job)).isEqualTo("0");
    }

    @Test
    @DisplayName("run.max.parallel = 1 for the tenant and one run in progress → 400 QUOTA_EXCEEDED, no run written")
    void theTenantParallelQuotaIsApplied() {
        FullContext.sql("insert into s_system.quota(id, tenant_id, key, level, scope, name, description, sku, \"limit\") values "
                + "('rq-parallel-a', '" + TENANT_A + "', 'run.max.parallel', 'job', 'tenant', 'Parallel runs', 'SEC-12', null, 1)");
        String running = createJob("Standard_Development_D1_v1");
        FullContext.sql("insert into s_system.run(id, tenant_id, project_id, job_id, infrastructure_id, device_id, created, description, "
                + "is_continuous, metadata, name, owner, status, parameters, updated) values "
                + "('rq-run-" + UUID.randomUUID() + "', '" + TENANT_A + "', '" + PROJECT_A + "', '" + running + "', '" + INFRA_A + "', null, "
                + "now(), 'in progress', false, '{}', 'in progress', 'c7-user-a', 'running', '[]', now())");
        String job = createJob("Standard_Development_D1_v1");

        EntityExchangeResult<String> result = launch(job);

        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("QUOTA_EXCEEDED").contains("run.max.parallel");
        assertThat(runsOf(job)).isEqualTo("0");
    }

    @Test
    @DisplayName("GET /quotas: run.max.parallel and runs.cpu.max return the current usage (one run in progress), not the counter")
    void theQuotaScreenShowsTheCurrentUsage() {
        // The database is shared by the context tests: tenant A already carries runs and
        // workspaces from other tests. We measure the DIFFERENCE due to a running run, not an absolute value.
        String before = quotas();
        String running = createJob("Standard_General_G1_v1"); // 2 vCPU, 8 GiB
        FullContext.sql("insert into s_system.run(id, tenant_id, project_id, job_id, infrastructure_id, device_id, created, description, "
                + "is_continuous, metadata, name, owner, status, parameters, updated) values "
                + "('rq-run-" + UUID.randomUUID() + "', '" + TENANT_A + "', '" + PROJECT_A + "', '" + running + "', '" + INFRA_A + "', null, "
                + "now(), 'in progress', false, '{}', 'in progress', 'c7-user-a', 'running', '[]', now())");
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
        assertThat(result.getStatus().value()).as("reponse: %s", result.getResponseBody()).isEqualTo(200);
        return result.getResponseBody();
    }

    /** {@code current} of the array object whose {@code key} equals {@code key}. */
    private static int current(String body, String key) {
        tools.jackson.databind.JsonNode quotas = new tools.jackson.databind.ObjectMapper().readTree(body);
        for (tools.jackson.databind.JsonNode quota : quotas) {
            if (key.equals(quota.path("key").asString())) {
                return quota.path("current").asInt();
            }
        }
        throw new AssertionError("quota " + key + " absent from " + body);
    }

    @Test
    @DisplayName("under the quotas: the launch is not refused by the quotas")
    void underTheQuotasTheRunIsNotRefusedByQuotas() {
        // The workspaces left by other tests on A count in the sum: we read it for A.
        FullContext.sql("insert into s_system.quota(id, tenant_id, key, level, scope, name, description, sku, \"limit\") values "
                + "('rq-cpu-a', '" + TENANT_A + "', 'runs.cpu.max', 'tenant', 'tenant', 'CPU', 'SEC-12', null, 100000), "
                + "('rq-memory-a', '" + TENANT_A + "', 'runs.memory.max', 'tenant', 'tenant', 'Memory', 'SEC-12', null, 100000)");
        String job = createJob("Standard_Development_D1_v1");

        EntityExchangeResult<String> result = launch(job);

        // The "admin" target cannot schedule: the launch fails FURTHER ON, not on a quota.
        assertThat(result.getResponseBody()).as("reponse: %s", result.getResponseBody()).doesNotContain("QUOTA_EXCEEDED");
    }

    // --- tooling -----------------------------------------------------------------------------

    /** In SQL: creation through the API is not the subject. */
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

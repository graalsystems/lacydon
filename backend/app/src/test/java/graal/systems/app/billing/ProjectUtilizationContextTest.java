package graal.systems.app.billing;

/*-
 * #%L
 * Graal Platform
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0089, workstreams 4 and 5, on the <strong>real</strong> context (real database, real bridges, {@code
 * saas} mode of the shared context):
 * <ul>
 *   <li>{@code GET /costs/projects} carries the utilization rate: the allocated amount of the {@code INSTANCE}
 *       usages × the size of the instance type, the metered consumption of EACH workload (recent fine-grained
 *       metering and old hourly aggregate), without counting another tenant;</li>
 *   <li>{@code GET /subscription-usage} answers 501 {@code feature_disabled} in {@code saas}.</li>
 * </ul>
 */
class ProjectUtilizationContextTest extends FullContextTest {

    static final String A = FullContext.TENANT_A;
    static final String B = FullContext.TENANT_B;
    static final MediaType COSTS = MediaType.parseMediaType("application/vnd.graal.systems.v1.costs+json");
    static final MediaType SUBSCRIPTION_USAGE = MediaType.parseMediaType("application/vnd.graal.systems.v1.subscription-usage+json");
    static final ObjectMapper JSON = new ObjectMapper();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        clean();
        FullContext.sql(
                // 2 vCPU, 4 GiB.
                "insert into s_system.instance_type(id, cpus, family, generation, gpus, memory, storage) values "
                        + "('pu-m', 2, 'pu', 1, 0, '4096MB', '10240MB')",
                "insert into s_billing.usage(id, tenant_id, product_type, product_reference, quantity, created, dimensions) values "
                        // run pu-r1: 60 min = 2 vCPU·h, 4 GiB·h — measured
                        + "('pu-u1', '" + A + "', 'INSTANCE', 'pu-m', 60, now(), '{\"project_id\":\"pu-p1\",\"job_id\":\"pu-j1\",\"run_id\":\"pu-r1\",\"instances\":\"1\"}'), "
                        // workspace pu-w1: a 30 min period closed now = 1 vCPU·h, 2 GiB·h — measured
                        + "('pu-u2', '" + A + "', 'INSTANCE', 'pu-m', 30, now() - interval '1 millisecond', '{\"project_id\":\"pu-p1\",\"workspace_id\":\"pu-w1\"}'), "
                        // run pu-r2: 60 min = 2 vCPU·h — NEVER metered
                        + "('pu-u3', '" + A + "', 'INSTANCE', 'pu-m', 60, now(), '{\"project_id\":\"pu-p1\",\"job_id\":\"pu-j1\",\"run_id\":\"pu-r2\",\"instances\":\"1\"}'), "
                        // project pu-p2: a run without metering
                        + "('pu-u4', '" + A + "', 'INSTANCE', 'pu-m', 30, now(), '{\"project_id\":\"pu-p2\",\"run_id\":\"pu-r3\"}')",
                // pu-r1, recent FINE-GRAINED metering: 60 readings × 500 m × 30 s = 0.25 vCPU·h; 60 × 1 GiB × 30 s = 0.5 GiB·h.
                "insert into s_system.resource_usage(tenant_id, scope_type, scope_id, project_id, job_id, pod, at, cpu_millicores, memory_bytes) "
                        + "select '" + A + "', 'run', 'pu-r1', 'pu-p1', 'pu-j1', 'pu-r1-pod', date_trunc('minute', now()) - (n * interval '30 seconds'), 500, 1073741824 "
                        + "from generate_series(1, 60) n",
                // pu-r1, old HOURLY AGGREGATE (10 days): 0.25 vCPU·h and 0.5 GiB·h more.
                "insert into s_system.resource_usage_hourly(tenant_id, scope_kind, scope_id, hour, samples, cpu_millicores_sum, "
                        + "cpu_millicores_max, memory_bytes_sum, memory_bytes_max) values ('" + A + "', 'run', 'pu-r1', "
                        + "date_trunc('hour', now() - interval '10 days'), 60, 30000, 500, 64424509440, 1073741824)",
                // pu-w1: 60 readings WITHIN its period × 1000 m × 30 s = 0.5 vCPU·h; × 1 GiB = 0.5 GiB·h.
                "insert into s_system.resource_usage(tenant_id, scope_type, scope_id, project_id, job_id, pod, at, cpu_millicores, memory_bytes) "
                        + "select '" + A + "', 'workspace', 'pu-w1', 'pu-p1', null, 'pu-w1-pod', now() - interval '29 minutes 50 seconds' + (n * interval '28 seconds'), 1000, 1073741824 "
                        + "from generate_series(0, 59) n",
                // … and OUTSIDE its period (one hour before): does not count.
                "insert into s_system.resource_usage(tenant_id, scope_type, scope_id, project_id, job_id, pod, at, cpu_millicores, memory_bytes) "
                        + "values ('" + A + "', 'workspace', 'pu-w1', 'pu-p1', null, 'pu-w1-pod', now() - interval '90 minutes', 999000, 1073741824)",
                // The same run in B: never counted for A.
                "insert into s_system.resource_usage(tenant_id, scope_type, scope_id, project_id, job_id, pod, at, cpu_millicores, memory_bytes) "
                        + "values ('" + B + "', 'run', 'pu-r1', 'pu-p1', 'pu-j1', 'pu-r1-pod', now() - interval '1 minute', 999000, 1073741824)");
    }

    @AfterEach
    void clean() {
        FullContext.sql(
                "delete from s_billing.usage where id like 'pu-%'",
                "delete from s_system.resource_usage where scope_id like 'pu-%'",
                "delete from s_system.resource_usage_hourly where scope_id like 'pu-%'",
                "delete from s_system.instance_type where id = 'pu-m'");
    }

    private static JsonNode project(JsonNode costs, String projectId) {
        for (JsonNode cost : costs) {
            if (projectId.equals(cost.path("project_id").asString())) {
                return cost;
            }
        }
        throw new AssertionError("project " + projectId + " missing from " + costs);
    }

    private static BigDecimal number(JsonNode node, String field) {
        assertThat(node.has(field)).as("%s in %s", field, node).isTrue();
        return new BigDecimal(node.path(field).asString());
    }

    @Test
    @DisplayName("GET /costs/projects: allocated, used, rate and coverage per project — load by load, without another tenant")
    void utilizationPerProject() {
        String body = this.client.get().uri("/api/v1/costs/projects")
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a")).header("X-Tenant", A)
                .accept(COSTS).exchange().expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody();
        JsonNode costs = JSON.readTree(body);
        JsonNode p1 = project(costs, "pu-p1");
        // Allocated: 2 + 1 + 2 = 5 vCPU·h; 4 + 2 + 4 = 10 GiB·h.
        assertThat(number(p1, "cpu_allocated_core_hours")).isEqualByComparingTo("5");
        assertThat(number(p1, "memory_allocated_gb_hours")).isEqualByComparingTo("10");
        // Used: pu-r1 0.25 (fine-grained) + 0.25 (aggregate); pu-w1 0.5 → 1 vCPU·h. Memory: 1 + 0.5 = 1.5 GiB·h.
        assertThat(number(p1, "cpu_used_core_hours")).isEqualByComparingTo("1");
        assertThat(number(p1, "memory_used_gb_hours")).isEqualByComparingTo("1.5");
        // Rate over the MEASURED workloads (pu-r1 + pu-w1 = 3 vCPU·h, 6 GiB·h), never over the total allocated.
        assertThat(number(p1, "cpu_utilization")).isEqualByComparingTo("0.3333");
        assertThat(number(p1, "memory_utilization")).isEqualByComparingTo("0.25");
        assertThat(number(p1, "utilization_coverage")).isEqualByComparingTo("0.6");

        // A project of which nothing is metered: the allocated amount, no rate (absent, not 0), zero coverage.
        JsonNode p2 = project(costs, "pu-p2");
        assertThat(number(p2, "cpu_allocated_core_hours")).isEqualByComparingTo("1");
        assertThat(p2.has("cpu_utilization")).as("unknown rate = absent: %s", p2).isFalse();
        assertThat(p2.has("cpu_used_core_hours")).isFalse();
        assertThat(number(p2, "utilization_coverage")).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("GET /subscription-usage in saas: 501 feature_disabled billing.vcpu-subscription, even for the platform administrator")
    void subscriptionUsageIsDisabledInSaas() {
        this.client.get().uri("/api/v1/subscription-usage")
                .header("Authorization", "Bearer " + FullContext.platformAdminToken()).header("X-Tenant", FullContext.ADMIN_TENANT)
                .accept(SUBSCRIPTION_USAGE).exchange().expectStatus().isEqualTo(501)
                .expectBody(String.class).value(b -> assertThat(b).contains("feature_disabled").contains("billing.vcpu-subscription"));
    }
}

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
 * ADR 0089, chantiers 4 et 5, sur le <strong>vrai</strong> contexte (vraie base, vrais ponts, mode {@code saas} du
 * contexte partagé) :
 * <ul>
 *   <li>{@code GET /costs/projects} porte le taux d'utilisation : l'alloué des usages {@code INSTANCE} × la taille du
 *       type d'instance, la consommation relevée de CHAQUE charge (relevé fin récent et cumul horaire ancien), sans
 *       compter un autre locataire ;</li>
 *   <li>{@code GET /subscription-usage} répond 501 {@code feature_disabled} en {@code saas}.</li>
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
                // 2 vCPU, 4 Gio.
                "insert into s_system.instance_type(id, cpus, family, generation, gpus, memory, storage) values "
                        + "('pu-m', 2, 'pu', 1, 0, '4096MB', '10240MB')",
                "insert into s_billing.usage(id, tenant_id, product_type, product_reference, quantity, created, dimensions) values "
                        // run pu-r1 : 60 min = 2 vCPU·h, 4 Gio·h — mesuré
                        + "('pu-u1', '" + A + "', 'INSTANCE', 'pu-m', 60, now(), '{\"project_id\":\"pu-p1\",\"job_id\":\"pu-j1\",\"run_id\":\"pu-r1\",\"instances\":\"1\"}'), "
                        // espace pu-w1 : une période de 30 min close maintenant = 1 vCPU·h, 2 Gio·h — mesuré
                        + "('pu-u2', '" + A + "', 'INSTANCE', 'pu-m', 30, now() - interval '1 millisecond', '{\"project_id\":\"pu-p1\",\"workspace_id\":\"pu-w1\"}'), "
                        // run pu-r2 : 60 min = 2 vCPU·h — JAMAIS relevé
                        + "('pu-u3', '" + A + "', 'INSTANCE', 'pu-m', 60, now(), '{\"project_id\":\"pu-p1\",\"job_id\":\"pu-j1\",\"run_id\":\"pu-r2\",\"instances\":\"1\"}'), "
                        // projet pu-p2 : un run sans relevé
                        + "('pu-u4', '" + A + "', 'INSTANCE', 'pu-m', 30, now(), '{\"project_id\":\"pu-p2\",\"run_id\":\"pu-r3\"}')",
                // pu-r1, relevé FIN récent : 60 relevés × 500 m × 30 s = 0,25 vCPU·h ; 60 × 1 Gio × 30 s = 0,5 Gio·h.
                "insert into s_system.resource_usage(tenant_id, scope_type, scope_id, project_id, job_id, pod, at, cpu_millicores, memory_bytes) "
                        + "select '" + A + "', 'run', 'pu-r1', 'pu-p1', 'pu-j1', 'pu-r1-pod', date_trunc('minute', now()) - (n * interval '30 seconds'), 500, 1073741824 "
                        + "from generate_series(1, 60) n",
                // pu-r1, CUMUL HORAIRE ancien (10 jours) : 0,25 vCPU·h et 0,5 Gio·h de plus.
                "insert into s_system.resource_usage_hourly(tenant_id, scope_kind, scope_id, hour, samples, cpu_millicores_sum, "
                        + "cpu_millicores_max, memory_bytes_sum, memory_bytes_max) values ('" + A + "', 'run', 'pu-r1', "
                        + "date_trunc('hour', now() - interval '10 days'), 60, 30000, 500, 64424509440, 1073741824)",
                // pu-w1 : 60 relevés DANS sa période × 1000 m × 30 s = 0,5 vCPU·h ; × 1 Gio = 0,5 Gio·h.
                "insert into s_system.resource_usage(tenant_id, scope_type, scope_id, project_id, job_id, pod, at, cpu_millicores, memory_bytes) "
                        + "select '" + A + "', 'workspace', 'pu-w1', 'pu-p1', null, 'pu-w1-pod', now() - interval '29 minutes 50 seconds' + (n * interval '28 seconds'), 1000, 1073741824 "
                        + "from generate_series(0, 59) n",
                // … et HORS de sa période (une heure avant) : ne compte pas.
                "insert into s_system.resource_usage(tenant_id, scope_type, scope_id, project_id, job_id, pod, at, cpu_millicores, memory_bytes) "
                        + "values ('" + A + "', 'workspace', 'pu-w1', 'pu-p1', null, 'pu-w1-pod', now() - interval '90 minutes', 999000, 1073741824)",
                // Le même run dans B : jamais compté pour A.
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
        throw new AssertionError("projet " + projectId + " absent de " + costs);
    }

    private static BigDecimal number(JsonNode node, String field) {
        assertThat(node.has(field)).as("%s dans %s", field, node).isTrue();
        return new BigDecimal(node.path(field).asString());
    }

    @Test
    @DisplayName("GET /costs/projects : alloué, utilisé, taux et couverture par projet — charge par charge, sans un autre locataire")
    void utilizationPerProject() {
        String body = this.client.get().uri("/api/v1/costs/projects")
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a")).header("X-Tenant", A)
                .accept(COSTS).exchange().expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody();
        JsonNode costs = JSON.readTree(body);
        JsonNode p1 = project(costs, "pu-p1");
        // Alloué : 2 + 1 + 2 = 5 vCPU·h ; 4 + 2 + 4 = 10 Gio·h.
        assertThat(number(p1, "cpu_allocated_core_hours")).isEqualByComparingTo("5");
        assertThat(number(p1, "memory_allocated_gb_hours")).isEqualByComparingTo("10");
        // Utilisé : pu-r1 0,25 (fin) + 0,25 (cumul) ; pu-w1 0,5 → 1 vCPU·h. Mémoire : 1 + 0,5 = 1,5 Gio·h.
        assertThat(number(p1, "cpu_used_core_hours")).isEqualByComparingTo("1");
        assertThat(number(p1, "memory_used_gb_hours")).isEqualByComparingTo("1.5");
        // Taux sur les charges MESURÉES (pu-r1 + pu-w1 = 3 vCPU·h, 6 Gio·h), jamais sur l'alloué total.
        assertThat(number(p1, "cpu_utilization")).isEqualByComparingTo("0.3333");
        assertThat(number(p1, "memory_utilization")).isEqualByComparingTo("0.25");
        assertThat(number(p1, "utilization_coverage")).isEqualByComparingTo("0.6");

        // Un projet dont rien n'est relevé : l'alloué, pas de taux (absent, pas 0), couverture nulle.
        JsonNode p2 = project(costs, "pu-p2");
        assertThat(number(p2, "cpu_allocated_core_hours")).isEqualByComparingTo("1");
        assertThat(p2.has("cpu_utilization")).as("taux inconnu = absent : %s", p2).isFalse();
        assertThat(p2.has("cpu_used_core_hours")).isFalse();
        assertThat(number(p2, "utilization_coverage")).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("GET /subscription-usage en saas : 501 feature_disabled billing.vcpu-subscription, même pour l'administrateur de la plateforme")
    void subscriptionUsageIsDisabledInSaas() {
        this.client.get().uri("/api/v1/subscription-usage")
                .header("Authorization", "Bearer " + FullContext.platformAdminToken()).header("X-Tenant", FullContext.ADMIN_TENANT)
                .accept(SUBSCRIPTION_USAGE).exchange().expectStatus().isEqualTo(501)
                .expectBody(String.class).value(b -> assertThat(b).contains("feature_disabled").contains("billing.vcpu-subscription"));
    }
}

package graal.systems.app.billing;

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
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F8.12 (2026-10-10) on the <strong>real</strong> context: the cost PER PROJECT is computed (metered
 * usage × price list) and served by {@code GET /costs/projects}; {@code GET /costs?for=project}
 * returns the same total and the breakdown by type; the usage dimensions are BOUND, no longer pasted into the SQL.
 */
class ProjectCostsContextTest extends FullContextTest {

    static final String A = FullContext.TENANT_A;
    static final String B = FullContext.TENANT_B;
    static final MediaType COSTS = MediaType.parseMediaType("application/vnd.graal.systems.v1.costs+json");
    static final ObjectMapper JSON = new ObjectMapper();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        clean();
        FullContext.sql(
                // €43,200 / month per instance = €1 per minute; €2 per GB of egress.
                "insert into s_billing.price(id, product_type, product_reference, amount, currency, created, metadata) values "
                        + "('pc-price-instance', 'INSTANCE', 'pc-instance', 43200.00, 'EUR', now(), null), "
                        + "('pc-price-egress', 'EGRESS', 'pc-egress', 2.00, 'EUR', now(), null)",
                "insert into s_billing.usage(id, tenant_id, product_type, product_reference, quantity, created, dimensions) values "
                        // project p1: 30 minutes of a run + 10 minutes of a workspace + 5 GB of egress = €50
                        + "('pc-u1', '" + A + "', 'INSTANCE', 'pc-instance', 30, now(), '{\"project_id\":\"pc-p1\",\"job_id\":\"j1\",\"run_id\":\"r1\"}'), "
                        + "('pc-u2', '" + A + "', 'INSTANCE', 'pc-instance', 10, now(), '{\"project_id\":\"pc-p1\",\"workspace_id\":\"w1\"}'), "
                        + "('pc-u3', '" + A + "', 'EGRESS', 'pc-egress', 5, now(), '{\"project_id\":\"pc-p1\",\"job_id\":\"j1\"}'), "
                        // project p2 : 7 minutes = 7 €
                        + "('pc-u4', '" + A + "', 'INSTANCE', 'pc-instance', 7, now(), '{\"project_id\":\"pc-p2\"}'), "
                        // without project: 3 minutes = €3, and a product without a price
                        + "('pc-u5', '" + A + "', 'INSTANCE', 'pc-instance', 3, now(), '{\"workspace_id\":\"w2\"}'), "
                        + "('pc-u6', '" + A + "', 'INSTANCE', 'pc-without-price', 99, now(), '{\"project_id\":\"pc-p2\"}'), "
                        // the same project in B: never counted for A
                        + "('pc-u7', '" + B + "', 'INSTANCE', 'pc-instance', 1000, now(), '{\"project_id\":\"pc-p1\"}')");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_billing.usage where id like 'pc-%'", "delete from s_billing.price where id like 'pc-%'");
    }

    private JsonNode get(String uri, String token) {
        String body = this.client.get().uri(uri)
                .header("Authorization", "Bearer " + token).header("X-Tenant", A).accept(COSTS)
                .exchange().expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody();
        return JSON.readTree(body);
    }

    private static JsonNode project(JsonNode costs, String projectId) {
        for (JsonNode cost : costs) {
            if (projectId == null ? !cost.has("project_id") : projectId.equals(cost.path("project_id").asString())) {
                return cost;
            }
        }
        throw new AssertionError("project " + projectId + " missing from " + costs);
    }

    @Test
    @DisplayName("GET /costs/projects: the cost of each project, by type, without leaking another tenant, from the most to the least expensive")
    void costsArePerProject() {
        JsonNode costs = get("/api/v1/costs/projects", FullContext.userToken(FullContext.REALM_A, "sub-a"));
        JsonNode p1 = project(costs, "pc-p1");
        assertThat(new BigDecimal(p1.path("amount").asString())).isEqualByComparingTo("50");
        assertThat(p1.path("currency").asString()).isEqualTo("EUR");
        assertThat(new BigDecimal(p1.path("by_type").path("INSTANCE").asString())).isEqualByComparingTo("40");
        assertThat(new BigDecimal(p1.path("by_type").path("EGRESS").asString())).isEqualByComparingTo("10");
        JsonNode p2 = project(costs, "pc-p2");
        assertThat(new BigDecimal(p2.path("amount").asString())).isEqualByComparingTo("7");
        assertThat(p2.path("unpriced").toString()).contains("INSTANCE/pc-without-price");
        // What is attached to no project has its own row, without project_id.
        assertThat(new BigDecimal(project(costs, null).path("amount").asString())).isGreaterThanOrEqualTo(new BigDecimal("3"));
        // From the most expensive to the least expensive.
        BigDecimal previous = null;
        for (JsonNode cost : costs) {
            BigDecimal amount = new BigDecimal(cost.path("amount").asString());
            if (previous != null) {
                assertThat(amount).isLessThanOrEqualTo(previous);
            }
            previous = amount;
        }
    }

    @Test
    @DisplayName("GET /costs?for=project: the same total and the detail by type (by_type is no longer empty)")
    void projectCostsMatch() {
        JsonNode p1 = get("/api/v1/costs?for=project&project=pc-p1", FullContext.userToken(FullContext.REALM_A, "sub-a"));
        assertThat(p1.toString()).contains("\"by_type\"");
        assertThat(new BigDecimal(p1.path("by_type").path("INSTANCE").asString())).isEqualByComparingTo("40");
        assertThat(new BigDecimal(p1.path("by_type").path("EGRESS").asString())).isEqualByComparingTo("10");
    }

    @Test
    @DisplayName("SQL injection through the dimension: the value is bound — nothing is read beyond the named project")
    void dimensionsAreBound() {
        String hostile = "pc-p1\"}' or '1'='1";
        JsonNode costs = get("/api/v1/costs?for=project&project=" + URLEncoder.encode(hostile, StandardCharsets.UTF_8),
                FullContext.userToken(FullContext.REALM_A, "sub-a"));
        // Before: the string closed the JSON literal and returned the usage of the WHOLE tenant.
        assertThat(costs.path("by_type").size()).as("no usage carries this project: %s", costs).isZero();
        assertThat(costs.path("budget").size()).isZero();
    }

    @Test
    @DisplayName("GET /costs/projects: reserved for /tenant/admin (403 for a member without the permission)")
    void costsByProjectAreGuarded() {
        this.client.get().uri("/api/v1/costs/projects")
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-c")).header("X-Tenant", A).accept(COSTS)
                .exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN)
                .expectBody().jsonPath("$.code").isEqualTo("UNAUTHORIZED");
    }
}

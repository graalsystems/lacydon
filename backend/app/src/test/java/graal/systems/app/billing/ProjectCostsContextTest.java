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
 * F8.12 (2026-10-10) sur le <strong>vrai</strong> contexte : le cout PAR PROJET est calcule (usage
 * releve × grille des prix) et servi par {@code GET /costs/projects} ; {@code GET /costs?for=project}
 * rend le meme total et le detail par type ; les dimensions d'usage sont LIEES, plus collees dans le SQL.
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
                // 43 200 € / mois l'instance = 1 € la minute ; 2 € le Go sorti.
                "insert into s_billing.price(id, product_type, product_reference, amount, currency, created, metadata) values "
                        + "('pc-price-instance', 'INSTANCE', 'pc-instance', 43200.00, 'EUR', now(), null), "
                        + "('pc-price-egress', 'EGRESS', 'pc-egress', 2.00, 'EUR', now(), null)",
                "insert into s_billing.usage(id, tenant_id, product_type, product_reference, quantity, created, dimensions) values "
                        // projet p1 : 30 minutes d'un run + 10 minutes d'un espace + 5 Go sortis = 50 €
                        + "('pc-u1', '" + A + "', 'INSTANCE', 'pc-instance', 30, now(), '{\"project_id\":\"pc-p1\",\"job_id\":\"j1\",\"run_id\":\"r1\"}'), "
                        + "('pc-u2', '" + A + "', 'INSTANCE', 'pc-instance', 10, now(), '{\"project_id\":\"pc-p1\",\"workspace_id\":\"w1\"}'), "
                        + "('pc-u3', '" + A + "', 'EGRESS', 'pc-egress', 5, now(), '{\"project_id\":\"pc-p1\",\"job_id\":\"j1\"}'), "
                        // projet p2 : 7 minutes = 7 €
                        + "('pc-u4', '" + A + "', 'INSTANCE', 'pc-instance', 7, now(), '{\"project_id\":\"pc-p2\"}'), "
                        // sans projet : 3 minutes = 3 €, et un produit sans prix
                        + "('pc-u5', '" + A + "', 'INSTANCE', 'pc-instance', 3, now(), '{\"workspace_id\":\"w2\"}'), "
                        + "('pc-u6', '" + A + "', 'INSTANCE', 'pc-sans-prix', 99, now(), '{\"project_id\":\"pc-p2\"}'), "
                        // le meme projet dans B : jamais compte pour A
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
        throw new AssertionError("projet " + projectId + " absent de " + costs);
    }

    @Test
    @DisplayName("GET /costs/projects : le cout de chaque projet, par type, sans fuite d'un autre locataire, du plus cher au moins cher")
    void costsArePerProject() {
        JsonNode costs = get("/api/v1/costs/projects", FullContext.userToken(FullContext.REALM_A, "sub-a"));
        JsonNode p1 = project(costs, "pc-p1");
        assertThat(new BigDecimal(p1.path("amount").asString())).isEqualByComparingTo("50");
        assertThat(p1.path("currency").asString()).isEqualTo("EUR");
        assertThat(new BigDecimal(p1.path("by_type").path("INSTANCE").asString())).isEqualByComparingTo("40");
        assertThat(new BigDecimal(p1.path("by_type").path("EGRESS").asString())).isEqualByComparingTo("10");
        JsonNode p2 = project(costs, "pc-p2");
        assertThat(new BigDecimal(p2.path("amount").asString())).isEqualByComparingTo("7");
        assertThat(p2.path("unpriced").toString()).contains("INSTANCE/pc-sans-prix");
        // Ce qui n'est rattache a aucun projet a sa ligne, sans project_id.
        assertThat(new BigDecimal(project(costs, null).path("amount").asString())).isGreaterThanOrEqualTo(new BigDecimal("3"));
        // Du plus cher au moins cher.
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
    @DisplayName("GET /costs?for=project : le meme total et le detail par type (by_type n'est plus vide)")
    void projectCostsMatch() {
        JsonNode p1 = get("/api/v1/costs?for=project&project=pc-p1", FullContext.userToken(FullContext.REALM_A, "sub-a"));
        assertThat(p1.toString()).contains("\"by_type\"");
        assertThat(new BigDecimal(p1.path("by_type").path("INSTANCE").asString())).isEqualByComparingTo("40");
        assertThat(new BigDecimal(p1.path("by_type").path("EGRESS").asString())).isEqualByComparingTo("10");
    }

    @Test
    @DisplayName("injection SQL par la dimension : la valeur est liee — rien n'est lu au-dela du projet nomme")
    void dimensionsAreBound() {
        String hostile = "pc-p1\"}' or '1'='1";
        JsonNode costs = get("/api/v1/costs?for=project&project=" + URLEncoder.encode(hostile, StandardCharsets.UTF_8),
                FullContext.userToken(FullContext.REALM_A, "sub-a"));
        // Avant : la chaine fermait le litteral JSON et rendait l'usage de TOUT le locataire.
        assertThat(costs.path("by_type").size()).as("aucun usage ne porte ce projet : %s", costs).isZero();
        assertThat(costs.path("budget").size()).isZero();
    }

    @Test
    @DisplayName("GET /costs/projects : reserve a /tenant/admin (403 pour un membre sans droit)")
    void costsByProjectAreGuarded() {
        this.client.get().uri("/api/v1/costs/projects")
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-c")).header("X-Tenant", A).accept(COSTS)
                .exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN)
                .expectBody().jsonPath("$.code").isEqualTo("UNAUTHORIZED");
    }
}

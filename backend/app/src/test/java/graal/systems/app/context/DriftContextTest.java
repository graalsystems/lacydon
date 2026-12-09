package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le suivi de dérive (F7.5) dans le VRAI contexte : un endpoint du locataire A reçoit des entrées
 * journalisées (une semaine stable, puis une journée décalée sur une variable), et le rapport désigne
 * exactement cette variable. Une variable catégorielle stable reste stable ; sans droit, 404.
 */
class DriftContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;

    private final ObjectMapper json = new ObjectMapper();
    private String endpoint;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        this.endpoint = "c7dr-endpoint-" + UUID.randomUUID();
        FullContext.sql("insert into s_system.endpoint(id, tenant_id, project_id, name, type, version, instance_type, owner, uri, created, updated) values "
                + "('" + this.endpoint + "', '" + TENANT_A + "', 'c7-projet-a', 'prevision-conso', 'mlflow', '1', 'small', 'c7-user-a', 'http://e', now(), now())");
    }

    private EntityExchangeResult<String> post(String subject, Object body) {
        return this.client.post().uri("/api/v1/endpoints/" + this.endpoint + "/samples")
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, subject)).header("X-Tenant", TENANT_A)
                .contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> get(String subject, String query) {
        return this.client.get().uri("/api/v1/endpoints/" + this.endpoint + "/drift" + query)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, subject)).header("X-Tenant", TENANT_A)
                .exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("une variable décalée est désignée en dérive, les autres restent stables")
    void aShiftedInputIsFlagged() {
        Random random = new Random(7);
        Instant now = Instant.now();
        List<Map<String, Object>> reference = new ArrayList<>();
        List<Map<String, Object>> current = new ArrayList<>();
        for (int i = 0; i < 600; i++) {
            Instant at = now.minus(Duration.ofDays(2)).minus(Duration.ofMinutes(i * 10L));
            reference.add(Map.of("timestamp", at.toString(), "features", Map.of("temperature", 15 + random.nextGaussian() * 3,
                    "region", i % 2 == 0 ? "nord" : "sud", "jour", (double) (i % 7)), "prediction", 100 + random.nextGaussian() * 5));
        }
        for (int i = 0; i < 300; i++) {
            Instant at = now.minus(Duration.ofMinutes(i * 4L + 1));
            current.add(Map.of("timestamp", at.toString(), "features", Map.of("temperature", 24 + random.nextGaussian() * 3,
                    "region", i % 2 == 0 ? "nord" : "sud", "jour", (double) (i % 7)), "prediction", 100 + random.nextGaussian() * 5));
        }
        assertThat(post("sub-a", Map.of("samples", reference)).getStatus().value()).isEqualTo(202);
        EntityExchangeResult<String> added = post("sub-a", Map.of("samples", current));
        assertThat(added.getStatus().value()).as(added.getResponseBody()).isEqualTo(202);
        assertThat(post("sub-c", Map.of("samples", current)).getStatus().value()).as("sans droit, l'endpoint est absent").isEqualTo(404);

        String q = "?reference_from=" + now.minus(Duration.ofDays(9)) + "&reference_to=" + now.minus(Duration.ofDays(1))
                + "&current_from=" + now.minus(Duration.ofDays(1)) + "&current_to=" + now.plusSeconds(1);
        EntityExchangeResult<String> r = get("sub-a", q);
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        JsonNode report = this.json.readTree(r.getResponseBody());
        assertThat(report.path("status").asText()).isEqualTo("drift");
        assertThat(report.path("reference").path("count").asInt()).isEqualTo(600);
        assertThat(report.path("current").path("count").asInt()).isEqualTo(300);
        Map<String, String> statuses = new java.util.HashMap<>();
        report.path("features").forEach(f -> statuses.put(f.path("name").asText(), f.path("status").asText()));
        assertThat(statuses).containsEntry("temperature", "drift").containsEntry("region", "stable").containsEntry("jour", "stable")
                .containsEntry("__prediction__", "stable");
        report.path("features").forEach(f -> {
            if ("temperature".equals(f.path("name").asText())) {
                assertThat(f.path("kind").asText()).isEqualTo("numeric");
                assertThat(f.path("p_value").asDouble()).isLessThan(1e-6);
            }
        });
        assertThat(get("sub-c", "").getStatus().value()).isEqualTo(404);
        JsonNode empty = this.json.readTree(get("sub-a", "?current_from=" + now.plus(Duration.ofDays(1)) + "&current_to=" + now.plus(Duration.ofDays(2)))
                .getResponseBody());
        assertThat(empty.path("status").asText()).isEqualTo("insufficient_data");
    }
}

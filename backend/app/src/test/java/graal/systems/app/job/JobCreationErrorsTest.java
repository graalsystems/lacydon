package graal.systems.app.job;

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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Un corps de job incomplet ou impossible répond 400 avec un code nommé, pas 500 « Unknown error »
 * (vrai contexte). Mesuré le 2026-10-01 : POST /projects/{id}/jobs sans {@code options} tombait en
 * NullPointerException dans {@code JobManager#checkInstanceTypes}.
 */
class JobCreationErrorsTest extends FullContextTest {

    static final MediaType JOB = MediaType.parseMediaType("application/vnd.graal.systems.v1.job+json");

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    @Test
    @DisplayName("sans options : 400 MISSING_PARAMETER, et aucune ligne")
    void optionsAreRequired() {
        String name = "jce-" + UUID.randomUUID();
        EntityExchangeResult<String> result = post(Map.of("name", name, "type", "bash", "identity_id", FullContext.IDENTITY_A));
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("MISSING_PARAMETER").contains("options");
        assertThat(FullContext.queryString("select count(*) from s_system.job where name = '" + name + "'")).isEqualTo("0");
    }

    @Test
    @DisplayName("GPU demandé pour un runtime qui n'en a pas : 400 INVALID_DEFINITION")
    void gpuOnPythonIsADefinitionError() {
        String name = "jce-" + UUID.randomUUID();
        EntityExchangeResult<String> result = post(Map.of("name", name, "identity_id", FullContext.IDENTITY_A,
                "options", Map.of("type", "python", "instance_type", "Standard_Development_D1_v1", "gpu", true)));
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("INVALID_DEFINITION").contains("GPU");
    }

    private EntityExchangeResult<String> post(Map<String, Object> body) {
        return this.client.post().uri("/api/v1/projects/c7-projet-a/jobs")
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .header("X-Tenant", FullContext.TENANT_A)
                .contentType(JOB)
                .accept(MediaType.ALL)
                .bodyValue(body)
                .exchange()
                .expectBody(String.class)
                .returnResult();
    }
}

// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.errors;

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import static org.assertj.core.api.Assertions.assertThat;

/** A broken JSON body → 400 MALFORMED_BODY in the REAL application, on a second endpoint. */
class MalformedBodyContextTest extends FullContextTest {

    static final MediaType PROJECT = MediaType.parseMediaType("application/vnd.graal.systems.v1.project+json");
    static final MediaType JSON_PATCH = MediaType.parseMediaType("application/json-patch+json");

    private String token;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        this.token = FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    @Test
    @DisplayName("POST /projects with broken JSON → 400 MALFORMED_BODY, body not echoed")
    void createProjectWithMalformedJson() {
        EntityExchangeResult<String> result = this.client.post().uri("/api/v1/projects")
                .header("Authorization", "Bearer " + this.token).header("X-Tenant", FullContext.TENANT_A)
                .contentType(PROJECT).accept(MediaType.ALL)
                .bodyValue("{\"name\": \"secret-not-to-copy-back")
                .exchange().expectBody(String.class).returnResult();
        assertThat(result.getStatus().value()).as("response: %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains(MalformedBodyWebExceptionHandler.CODE).doesNotContain("secret-not-to-copy-back");
    }

    @Test
    @DisplayName("PATCH /projects/{id}: a broken JSON Patch document → 400 MALFORMED_BODY")
    void patchProjectWithMalformedJson() {
        EntityExchangeResult<String> result = this.client.patch().uri("/api/v1/projects/c7-project-a")
                .header("Authorization", "Bearer " + this.token).header("X-Tenant", FullContext.TENANT_A)
                .contentType(JSON_PATCH).accept(MediaType.ALL)
                .bodyValue("[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"secret-not-to-copy-back}]")
                .exchange().expectBody(String.class).returnResult();
        assertThat(result.getStatus().value()).as("response: %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains(MalformedBodyWebExceptionHandler.CODE).doesNotContain("secret-not-to-copy-back");
    }
}

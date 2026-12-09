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

/** Un corps JSON cassé → 400 MALFORMED_BODY dans la VRAIE application, sur un second endpoint. */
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
    @DisplayName("POST /projects au JSON cassé → 400 MALFORMED_BODY, corps non recopié")
    void createProjectWithMalformedJson() {
        EntityExchangeResult<String> result = this.client.post().uri("/api/v1/projects")
                .header("Authorization", "Bearer " + this.token).header("X-Tenant", FullContext.TENANT_A)
                .contentType(PROJECT).accept(MediaType.ALL)
                .bodyValue("{\"name\": \"secret-a-ne-pas-recopier")
                .exchange().expectBody(String.class).returnResult();
        assertThat(result.getStatus().value()).as("réponse : %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains(MalformedBodyWebExceptionHandler.CODE).doesNotContain("secret-a-ne-pas-recopier");
    }

    @Test
    @DisplayName("PATCH /projects/{id} : un document JSON Patch cassé → 400 MALFORMED_BODY")
    void patchProjectWithMalformedJson() {
        EntityExchangeResult<String> result = this.client.patch().uri("/api/v1/projects/c7-projet-a")
                .header("Authorization", "Bearer " + this.token).header("X-Tenant", FullContext.TENANT_A)
                .contentType(JSON_PATCH).accept(MediaType.ALL)
                .bodyValue("[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"secret-a-ne-pas-recopier}]")
                .exchange().expectBody(String.class).returnResult();
        assertThat(result.getStatus().value()).as("réponse : %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains(MalformedBodyWebExceptionHandler.CODE).doesNotContain("secret-a-ne-pas-recopier");
    }
}

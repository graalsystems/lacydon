package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Review of 2026-10-25: the response of {@code PATCH /identities/{id}} was returned WITHOUT a view, hence with
 * the unsealed secret ({@code IdentityManager.updateIdentity} returns the opened identity), to any editor of
 * the identity. It now follows the view of reads; a {@code copy} of the secret into the description is refused.
 */
class IdentityPatchViewContextTest extends FullContextTest {

    static final MediaType IDENTITY = MediaType.parseMediaType("application/vnd.graal.systems.v1.identity+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");

    /**
     * Restored BEFORE too: the context is shared, and `NoServerErrorOnWritesTest` patches the same
     * identity (`/description` = "plausible") without restoring it — depending on class order, this test
     * inherited its value (verify of 2026-10-25, red in the full suite, green alone).
     */
    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        restore();
    }

    /** The row of the shared identity is restored as the seed writes it (the PATCH reseals it). */
    @AfterEach
    void restore() {
        FullContext.sql("update s_iam.identity set description = 'test identity', secret = 'initial-test-secret' where id = '"
                + FullContext.IDENTITY_A + "'");
    }

    private EntityExchangeResult<String> patch(String body) {
        return this.client.patch().uri("/api/v1/identities/" + FullContext.IDENTITY_A)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .header("X-Tenant", FullContext.TENANT_A)
                .contentType(PATCH).accept(IDENTITY)
                .bodyValue(body).exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("the tenant administrator (not the platform's): the PATCH response does not return the secret")
    void patchResponseHidesTheSecret() {
        EntityExchangeResult<String> result = patch("[{\"op\": \"replace\", \"path\": \"/description\", \"value\": \"after\"}]");
        assertThat(result.getStatus().value()).isEqualTo(200);
        assertThat(result.getResponseBody()).contains("after").doesNotContain("initial-test-secret").doesNotContain("\"secret\"");
    }

    @Test
    @DisplayName("copy /secret → /description: 400, nothing written, the secret absent from the response")
    void copyOfTheSecretIsRefused() {
        EntityExchangeResult<String> result = patch("[{\"op\": \"copy\", \"from\": \"/secret\", \"path\": \"/description\"}]");
        assertThat(result.getStatus().value()).isEqualTo(400);
        assertThat(result.getResponseBody()).doesNotContain("initial-test-secret");
        assertThat(FullContext.queryString("select description from s_iam.identity where id = '" + FullContext.IDENTITY_A + "'"))
                .isEqualTo("test identity");
    }
}

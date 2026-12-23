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
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0121: {@code graal.iam.scim.enabled=false} — the administration AND the public SCIM server answer 501
 * {@code feature_disabled} (the contract fallback), never 404 nor 401: "it exists and it is off". The line of
 * {@code flags/flags.tsv} measures it for the administration; this test, for the public route, without token.
 */
class ScimCutContextTest extends FullContextTest {

    @DynamicPropertySource
    static void scimCut(DynamicPropertyRegistry registry) {
        registry.add("graal.iam.scim.enabled", () -> "false");
    }

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    @Test
    @DisplayName("off: 501 feature_disabled on the administration and on the SCIM server, with or without a token")
    void cutIs501() {
        EntityExchangeResult<String> admin = this.client.get().uri("/api/v1/scim/configuration").accept(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .header("X-Tenant", FullContext.TENANT_A)
                .exchange().expectBody(String.class).returnResult();
        assertThat(admin.getStatus().value()).as("%s", admin.getResponseBody()).isEqualTo(501);
        assertThat(admin.getResponseBody()).contains("feature_disabled");

        for (String authorization : new String[]{null, "Bearer graal_scim_quelconque"}) {
            var spec = this.client.get().uri("/api/v1/scim/v2/" + FullContext.TENANT_A + "/Users?filter=userName%20eq%20%22x%22");
            if (authorization != null) {
                spec = spec.header(HttpHeaders.AUTHORIZATION, authorization);
            }
            EntityExchangeResult<String> server = spec.exchange().expectBody(String.class).returnResult();
            assertThat(server.getStatus().value()).as("%s: %s", authorization, server.getResponseBody()).isEqualTo(501);
            assertThat(server.getResponseBody()).contains("feature_disabled");
        }
        EntityExchangeResult<String> post = this.client.post().uri("/api/v1/scim/v2/" + FullContext.TENANT_A + "/Users")
                .contentType(MediaType.parseMediaType("application/scim+json")).bodyValue("{\"userName\":\"x\"}")
                .exchange().expectBody(String.class).returnResult();
        assertThat(post.getStatus().value()).isEqualTo(501);
    }
}

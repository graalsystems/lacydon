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

/**
 * {@code POST /api/v1/client-errors} in the REAL {@code graal-api} (single security chain, routers,
 * contract fallback): an anonymous caller is refused (401), a tenant member WITHOUT assignment reports (202 —
 * they only talk about their session), an invalid body receives the handler's 400 and not the fallback's 501.
 * The other statuses (413, 429, 501): {@code ClientErrorHandlerTest}.
 */
class ClientErrorsContextTest extends FullContextTest {

    static final MediaType CLIENT_ERROR = MediaType.parseMediaType("application/vnd.graal.systems.v1.clienterror+json");
    static final String VALID = "{\"kind\":\"render\",\"message\":\"Cannot read properties of undefined\",\"route\":\"/c7-tenant-a/jobs\"}";

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    @Test
    @DisplayName("anonymous: 401")
    void anonymousIsRefused() {
        this.client.post().uri("/api/v1/client-errors").header("X-Tenant", FullContext.TENANT_A)
                .contentType(CLIENT_ERROR).bodyValue(VALID).exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("member without an assignment: 202; invalid body: 400 from the handler")
    void aMemberReports() {
        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        this.client.post().uri("/api/v1/client-errors").header("X-Tenant", FullContext.TENANT_A)
                .header("Authorization", "Bearer " + carole)
                .contentType(CLIENT_ERROR).bodyValue(VALID).exchange()
                .expectStatus().isAccepted();
        this.client.post().uri("/api/v1/client-errors").header("X-Tenant", FullContext.TENANT_A)
                .header("Authorization", "Bearer " + carole)
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"kind\":\"render\"}").exchange()
                .expectStatus().isBadRequest()
                .expectBody().jsonPath("$.code").isEqualTo("CLIENT_ERROR_INVALID");
    }
}

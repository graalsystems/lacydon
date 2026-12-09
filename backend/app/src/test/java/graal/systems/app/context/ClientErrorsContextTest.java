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
 * {@code POST /api/v1/client-errors} dans le VRAI {@code graal-api} (chaîne de sécurité unique, routeurs,
 * repli du contrat) : un anonyme est refusé (401), un membre du locataire SANS affectation rapporte (202 —
 * il ne parle que de sa session), un corps invalide reçoit le 400 du handler et pas le 501 du repli.
 * Les autres statuts (413, 429, 501) : {@code ClientErrorHandlerTest}.
 */
class ClientErrorsContextTest extends FullContextTest {

    static final MediaType CLIENT_ERROR = MediaType.parseMediaType("application/vnd.graal.systems.v1.clienterror+json");
    static final String VALID = "{\"kind\":\"render\",\"message\":\"Cannot read properties of undefined\",\"route\":\"/c7-locataire-a/jobs\"}";

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    @Test
    @DisplayName("anonyme : 401")
    void anonymousIsRefused() {
        this.client.post().uri("/api/v1/client-errors").header("X-Tenant", FullContext.TENANT_A)
                .contentType(CLIENT_ERROR).bodyValue(VALID).exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("membre sans affectation : 202 ; corps invalide : 400 du handler")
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

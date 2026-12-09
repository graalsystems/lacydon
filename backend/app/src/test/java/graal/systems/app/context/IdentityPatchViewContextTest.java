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
 * Revue du 2026-10-25 : la réponse de {@code PATCH /identities/{id}} était rendue SANS vue, donc avec le secret
 * descellé ({@code IdentityManager.updateIdentity} rend l'identité ouverte), à tout éditeur de l'identité. Elle
 * suit maintenant la vue des lectures ; un {@code copy} du secret vers la description est refusé.
 */
class IdentityPatchViewContextTest extends FullContextTest {

    static final MediaType IDENTITY = MediaType.parseMediaType("application/vnd.graal.systems.v1.identity+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");

    /**
     * Remise AVANT aussi : le contexte est partagé, et `NoServerErrorOnWritesTest` patche la même
     * identité (`/description` = « plausible ») sans la rétablir — selon l'ordre des classes, ce test
     * héritait de sa valeur (verify du 2026-10-25, rouge en suite complète, vert seul).
     */
    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        restore();
    }

    /** La ligne de l'identité partagée est remise telle que le seed l'écrit (le PATCH la rescelle). */
    @AfterEach
    void restore() {
        FullContext.sql("update s_iam.identity set description = 'identite de test', secret = 'secret-initial-de-test' where id = '"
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
    @DisplayName("l'administrateur du locataire (pas de la plateforme) : la réponse du PATCH ne rend pas le secret")
    void patchResponseHidesTheSecret() {
        EntityExchangeResult<String> result = patch("[{\"op\": \"replace\", \"path\": \"/description\", \"value\": \"apres\"}]");
        assertThat(result.getStatus().value()).isEqualTo(200);
        assertThat(result.getResponseBody()).contains("apres").doesNotContain("secret-initial-de-test").doesNotContain("\"secret\"");
    }

    @Test
    @DisplayName("copy /secret → /description : 400, rien d'écrit, le secret absent de la réponse")
    void copyOfTheSecretIsRefused() {
        EntityExchangeResult<String> result = patch("[{\"op\": \"copy\", \"from\": \"/secret\", \"path\": \"/description\"}]");
        assertThat(result.getStatus().value()).isEqualTo(400);
        assertThat(result.getResponseBody()).doesNotContain("secret-initial-de-test");
        assertThat(FullContext.queryString("select description from s_iam.identity where id = '" + FullContext.IDENTITY_A + "'"))
                .isEqualTo("identite de test");
    }
}

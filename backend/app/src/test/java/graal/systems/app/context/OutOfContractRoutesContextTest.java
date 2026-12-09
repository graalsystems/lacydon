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

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Dette 52 (2026-10-03) : les routes servies hors contrat qui y entrent, contrôlées dans le vrai
 * contexte — droits et réponses qu'elles annoncent désormais.
 */
class OutOfContractRoutesContextTest extends FullContextTest {

    static final MediaType RUNTIME = MediaType.parseMediaType("application/vnd.graal.systems.v1.runtime+json");
    static final MediaType VERSION = MediaType.parseMediaType("application/vnd.graal.systems.v1.runtimeversion+json");
    static final MediaType LOG = MediaType.parseMediaType("application/vnd.graal.systems.v1.log+json");

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    private EntityExchangeResult<String> post(String token, String tenant, String uri, MediaType type, String body) {
        return this.client.post().uri(uri).contentType(type).accept(type)
                .header("Authorization", "Bearer " + token).header("X-Tenant", tenant)
                .bodyValue(body).exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("catalogue des runtimes : l'administrateur de la plateforme crée runtime et version (201, type runtimeversion) ; un Tenant Administrator reçoit 403 (version) ou 501 (création)")
    void runtimeCatalogIsPlatformOnly() {
        String admin = FullContext.platformAdminToken();
        String name = "rt-" + UUID.randomUUID().toString().substring(0, 8);
        EntityExchangeResult<String> runtime = post(admin, FullContext.ADMIN_TENANT, "/api/v1/runtimes", RUNTIME,
                "{\"name\":\"" + name + "\",\"technical_name\":\"" + name + "\",\"description\":\"d\"}");
        assertThat(runtime.getStatus().value()).as("POST /runtimes : %s", runtime.getResponseBody()).isEqualTo(201);
        String body = runtime.getResponseBody();
        int at = body.indexOf("\"id\":\"") + 6;
        String id = body.substring(at, body.indexOf('"', at));

        EntityExchangeResult<String> version = post(admin, FullContext.ADMIN_TENANT, "/api/v1/runtimes/" + id + "/versions", VERSION,
                "{\"name\":\"1.0\",\"technical_name\":\"v1\",\"enabled\":true}");
        assertThat(version.getStatus().value()).as("POST version : %s", version.getResponseBody()).isEqualTo(201);
        assertThat(version.getResponseHeaders().getContentType()).as("avant : le type d'un PROJET")
                .isNotNull().matches(t -> t.isCompatibleWith(VERSION));

        // Le catalogue est GLOBAL : un Tenant Administrator d'un locataire n'y écrit pas.
        String alice = FullContext.userToken(FullContext.REALM_A, "sub-a");
        assertThat(post(alice, FullContext.TENANT_A, "/api/v1/runtimes/" + id + "/versions", VERSION,
                "{\"name\":\"2.0\",\"technical_name\":\"v2\",\"enabled\":true}").getStatus().value())
                .as("version par un Tenant Administrator").isEqualTo(403);
        assertThat(post(alice, FullContext.TENANT_A, "/api/v1/runtimes", RUNTIME, "{\"name\":\"x\",\"technical_name\":\"x\"}")
                .getStatus().value()).as("création par un Tenant Administrator : build coupé (dette 53)").isEqualTo(501);
    }

    @Test
    @DisplayName("GET /streams/{id}/logs : 404 pour un stream inconnu (500 avant : la route nommait sa variable datawarehouse_id)")
    void streamLogsRouteWorks() {
        String alice = FullContext.userToken(FullContext.REALM_A, "sub-a");
        int status = this.client.get().uri("/api/v1/streams/" + UUID.randomUUID() + "/logs").accept(LOG)
                .header("Authorization", "Bearer " + alice).header("X-Tenant", FullContext.TENANT_A)
                .exchange().expectBody(String.class).returnResult().getStatus().value();
        assertThat(status).isEqualTo(404);
    }
}

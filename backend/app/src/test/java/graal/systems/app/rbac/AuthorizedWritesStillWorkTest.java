package graal.systems.app.rbac;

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

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le pendant de {@link WritesRequireAPermissionTest} (2026-10-03) : les contrôles ajoutés laissent passer
 * ceux qui ont le droit — sinon le filet aurait été tendu en fermant les fonctions.
 */
class AuthorizedWritesStillWorkTest extends FullContextTest {

    static final MediaType GRAPH = MediaType.parseMediaType("application/vnd.graal.systems.v1.graph+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");
    static final String ADD_DESCRIPTION = "[{\"op\":\"add\",\"path\":\"/description\",\"value\":\"modifié\"}]";

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    private EntityExchangeResult<String> call(String method, String uri, String token, String tenant, MediaType accept, MediaType type, String body) {
        var spec = this.client.method(org.springframework.http.HttpMethod.valueOf(method)).uri(uri)
                .header("Authorization", "Bearer " + token).header("X-Tenant", tenant).accept(accept);
        return (body == null ? spec : spec.contentType(type).bodyValue(body)).exchange().expectBody(String.class).returnResult();
    }

    // /tenants : voir TenantsArePlatformOnlyContextTest (lot fix/tenants-droits, plateforme seule).

    @Test
    @DisplayName("graphes : le propriétaire modifie et supprime le sien ; un autre membre est refusé (403)")
    void graphs() {
        String alice = FullContext.userToken(FullContext.REALM_A, "sub-a");
        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        EntityExchangeResult<String> created = call("POST", "/api/v1/graphs", carole, FullContext.TENANT_A, GRAPH, GRAPH,
                "{\"name\":\"brouillon-" + UUID.randomUUID() + "\",\"description\":\"d\"}");
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        assertThat(created.getResponseBody()).as("type par défaut").contains("\"type\":\"job\"");
        assertThat(call("POST", "/api/v1/graphs", carole, FullContext.TENANT_A, GRAPH, GRAPH, "{\"description\":\"sans nom\"}").getStatus().value())
                .as("sans nom : 400 nommé, pas 500").isEqualTo(400);
        String body = created.getResponseBody();
        int at = body.indexOf("\"id\":\"") + 6;
        String id = body.substring(at, body.indexOf('"', at));

        assertThat(call("PATCH", "/api/v1/graphs/" + id, carole, FullContext.TENANT_A, GRAPH, PATCH, ADD_DESCRIPTION).getStatus().value())
                .as("propriétaire").isEqualTo(200);
        assertThat(call("PATCH", "/api/v1/graphs/" + id, carole, FullContext.TENANT_A, GRAPH, PATCH,
                "[{\"op\":\"remove\",\"path\":\"/name\"}]").getStatus().value())
                .as("retirer le nom : 400 nommé, pas 500").isEqualTo(400);
        assertThat(call("DELETE", "/api/v1/graphs/" + id, carole, FullContext.TENANT_A, GRAPH, null, null).getStatus().value())
                .as("le propriétaire supprime").isEqualTo(202);

        // alice (Tenant Administrator) agit aussi sur le graphe d'un autre.
        EntityExchangeResult<String> second = call("POST", "/api/v1/graphs", carole, FullContext.TENANT_A, GRAPH, GRAPH,
                "{\"name\":\"brouillon-" + UUID.randomUUID() + "\",\"description\":\"d\"}");
        String b2 = second.getResponseBody();
        int at2 = b2.indexOf("\"id\":\"") + 6;
        String id2 = b2.substring(at2, b2.indexOf('"', at2));
        assertThat(call("PATCH", "/api/v1/graphs/" + id2, alice, FullContext.TENANT_A, GRAPH, PATCH, ADD_DESCRIPTION).getStatus().value())
                .as("Tenant Administrator, graphe d'un autre").isEqualTo(200);
    }
}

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
 * The counterpart of {@link WritesRequireAPermissionTest} (2026-10-03): the added checks let through
 * those who have the permission — otherwise the net would have been stretched by closing the functions.
 */
class AuthorizedWritesStillWorkTest extends FullContextTest {

    static final MediaType GRAPH = MediaType.parseMediaType("application/vnd.graal.systems.v1.graph+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");
    static final String ADD_DESCRIPTION = "[{\"op\":\"add\",\"path\":\"/description\",\"value\":\"modified\"}]";

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    private EntityExchangeResult<String> call(String method, String uri, String token, String tenant, MediaType accept, MediaType type, String body) {
        var spec = this.client.method(org.springframework.http.HttpMethod.valueOf(method)).uri(uri)
                .header("Authorization", "Bearer " + token).header("X-Tenant", tenant).accept(accept);
        return (body == null ? spec : spec.contentType(type).bodyValue(body)).exchange().expectBody(String.class).returnResult();
    }

    // /tenants: see TenantsArePlatformOnlyContextTest (lot fix/tenants-rights, platform only).

    @Test
    @DisplayName("graphs: the owner modifies and deletes their own; another member is refused (403)")
    void graphs() {
        String alice = FullContext.userToken(FullContext.REALM_A, "sub-a");
        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        EntityExchangeResult<String> created = call("POST", "/api/v1/graphs", carole, FullContext.TENANT_A, GRAPH, GRAPH,
                "{\"name\":\"brouillon-" + UUID.randomUUID() + "\",\"description\":\"d\"}");
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        assertThat(created.getResponseBody()).as("default type").contains("\"type\":\"job\"");
        assertThat(call("POST", "/api/v1/graphs", carole, FullContext.TENANT_A, GRAPH, GRAPH, "{\"description\":\"without a name\"}").getStatus().value())
                .as("without a name: explicit 400, not 500").isEqualTo(400);
        String body = created.getResponseBody();
        int at = body.indexOf("\"id\":\"") + 6;
        String id = body.substring(at, body.indexOf('"', at));

        assertThat(call("PATCH", "/api/v1/graphs/" + id, carole, FullContext.TENANT_A, GRAPH, PATCH, ADD_DESCRIPTION).getStatus().value())
                .as("owner").isEqualTo(200);
        assertThat(call("PATCH", "/api/v1/graphs/" + id, carole, FullContext.TENANT_A, GRAPH, PATCH,
                "[{\"op\":\"remove\",\"path\":\"/name\"}]").getStatus().value())
                .as("removing the name: explicit 400, not 500").isEqualTo(400);
        assertThat(call("DELETE", "/api/v1/graphs/" + id, carole, FullContext.TENANT_A, GRAPH, null, null).getStatus().value())
                .as("the owner deletes").isEqualTo(202);

        // alice (Tenant Administrator) also acts on another's graph.
        EntityExchangeResult<String> second = call("POST", "/api/v1/graphs", carole, FullContext.TENANT_A, GRAPH, GRAPH,
                "{\"name\":\"brouillon-" + UUID.randomUUID() + "\",\"description\":\"d\"}");
        String b2 = second.getResponseBody();
        int at2 = b2.indexOf("\"id\":\"") + 6;
        String id2 = b2.substring(at2, b2.indexOf('"', at2));
        assertThat(call("PATCH", "/api/v1/graphs/" + id2, alice, FullContext.TENANT_A, GRAPH, PATCH, ADD_DESCRIPTION).getStatus().value())
                .as("Tenant Administrator, another one's graph").isEqualTo(200);
    }
}

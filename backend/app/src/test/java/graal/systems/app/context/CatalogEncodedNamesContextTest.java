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

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The name of a database of the {@code lineage} layer is that of OpenLineage ({@code postgres://host:5432}):
 * the console encodes it into one segment. Measured in prod on 2026-11-08: {@code GET
 * /api/v1/layers/lineage/databases/postgres%3A%2F%2F…} → 400 without a body (Spring Security 7 firewall),
 * before authentication. In the REAL {@code graal-api}: the catalog admits the encoded {@code /}, the rest of
 * the API does not, and the encoded dot remains refused everywhere.
 */
class CatalogEncodedNamesContextTest extends FullContextTest {

    static final String LINEAGE_DB = "/api/v1/layers/lineage/databases/postgres%3A%2F%2Fdw-4c69.graal-c360.svc%3A5432";

    /** The path is sent AS IS (encoded), as from a real client: a URI template would re-encode it (%2F → %252F). */
    private URI url(String path) {
        return URI.create("http://localhost:" + this.context.getEnvironment().getProperty("local.server.port") + path);
    }

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    @Test
    @DisplayName("catalog, anonymous: 401 (the chain is reached), not the firewall's 400")
    void anonymousReachesTheChain() {
        this.client.get().uri(url(LINEAGE_DB)).header("X-Tenant", FullContext.TENANT_A).exchange()
                .expectStatus().isUnauthorized();
        this.client.get().uri(url(LINEAGE_DB + "/tables/curated%2Fconso")).header("X-Tenant", FullContext.TENANT_A)
                .exchange().expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("catalog, member: the handler answers (neither a firewall 400, nor 5xx)")
    void aMemberReachesTheHandler() {
        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        int status = this.client.get().uri(url(LINEAGE_DB)).header("X-Tenant", FullContext.TENANT_A)
                .header("Authorization", "Bearer " + carole)
                .header("Accept", "application/vnd.graal.systems.v1.database+json")
                .exchange().returnResult(Void.class).getStatus().value();
        assertThat(status).as("handler status").isNotEqualTo(400).isLessThan(500);
    }

    @Test
    @DisplayName("outside the catalog, or encoded dot: still refused by the firewall (400)")
    void elsewhereTheFirewallStaysStrict() {
        for (String path : new String[]{"/api/v1/projects/a%2Fb", "/mlflow/c7-tenant-a/p/api/2.0/mlflow/..%2F..%2Fx",
                "/iceberg/c7-tenant-a/v1/namespaces%2F..", "/api/v1/layers/lineage/databases/%2e%2e"}) {
            int status = this.client.get().uri(url(path)).header("X-Tenant", FullContext.TENANT_A).exchange()
                    .returnResult(Void.class).getStatus().value();
            assertThat(status).as(path).isEqualTo(400);
        }
    }
}

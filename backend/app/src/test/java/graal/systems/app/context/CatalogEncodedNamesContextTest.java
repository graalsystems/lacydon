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
 * Le nom d'une base de la couche {@code lineage} est celui d'OpenLineage ({@code postgres://hôte:5432}) : la console
 * l'encode dans un segment. Mesuré en prod le 2026-11-08 : {@code GET /api/v1/layers/lineage/databases/postgres%3A%2F%2F…}
 * → 400 sans corps (pare-feu de Spring Security 7), avant l'authentification. Dans le VRAI {@code graal-api} :
 * le catalogue admet le {@code /} encodé, le reste de l'API non, et le point encodé reste refusé partout.
 */
class CatalogEncodedNamesContextTest extends FullContextTest {

    static final String LINEAGE_DB = "/api/v1/layers/lineage/databases/postgres%3A%2F%2Fdw-4c69.graal-c360.svc%3A5432";

    /** Le chemin part TEL QUEL (encodé), comme d'un vrai client : un gabarit d'URI le ré-encoderait (%2F → %252F). */
    private URI url(String path) {
        return URI.create("http://localhost:" + this.context.getEnvironment().getProperty("local.server.port") + path);
    }

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    @Test
    @DisplayName("catalogue, anonyme : 401 (la chaîne est atteinte), pas le 400 du pare-feu")
    void anonymousReachesTheChain() {
        this.client.get().uri(url(LINEAGE_DB)).header("X-Tenant", FullContext.TENANT_A).exchange()
                .expectStatus().isUnauthorized();
        this.client.get().uri(url(LINEAGE_DB + "/tables/curated%2Fconso")).header("X-Tenant", FullContext.TENANT_A)
                .exchange().expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("catalogue, membre : le handler répond (ni 400 du pare-feu, ni 5xx)")
    void aMemberReachesTheHandler() {
        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        int status = this.client.get().uri(url(LINEAGE_DB)).header("X-Tenant", FullContext.TENANT_A)
                .header("Authorization", "Bearer " + carole)
                .header("Accept", "application/vnd.graal.systems.v1.database+json")
                .exchange().returnResult(Void.class).getStatus().value();
        assertThat(status).as("statut du handler").isNotEqualTo(400).isLessThan(500);
    }

    @Test
    @DisplayName("hors catalogue, ou point encodé : toujours refusé par le pare-feu (400)")
    void elsewhereTheFirewallStaysStrict() {
        for (String path : new String[]{"/api/v1/projects/a%2Fb", "/mlflow/c7-locataire-a/p/api/2.0/mlflow/..%2F..%2Fx",
                "/iceberg/c7-locataire-a/v1/namespaces%2F..", "/api/v1/layers/lineage/databases/%2e%2e"}) {
            int status = this.client.get().uri(url(path)).header("X-Tenant", FullContext.TENANT_A).exchange()
                    .returnResult(Void.class).getStatus().value();
            assertThat(status).as(path).isEqualTo(400);
        }
    }
}

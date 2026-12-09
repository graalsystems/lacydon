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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Usages et coûts (2026-10-05, dette MOYENNE du balayage des lectures) : tout membre lisait la facturation de
 * tous les projets du locataire. Désormais le locataire entier pour /tenant/admin ; une ressource (projet, job,
 * workflow) pour qui peut la lire, ou l'administrateur du locataire. Sinon : 403.
 */
class UsagesReadContextTest extends FullContextTest {

    static final MediaType USAGE = MediaType.parseMediaType("application/vnd.graal.systems.v1.usage+json");
    static final MediaType COSTS = MediaType.parseMediaType("application/vnd.graal.systems.v1.costs+json");
    static final String PROJECT = "c7-projet-a";
    static final String PROJECT_READER = "0000-0000-0000-0007";

    private final String caroleReadsTheProject = "ra-carole-" + UUID.randomUUID();

    @BeforeEach
    void seed() throws Exception {
        FullContext.seedTwoTenants();
        assertThat(RealResources.seed()).as("fixtures").isEmpty();
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_iam.role_assignment where id = '" + this.caroleReadsTheProject + "'");
    }

    @AfterAll
    static void purge() throws Exception {
        assertThat(RealResources.purge()).as("lignes du balayage non retirées").isEmpty();
    }

    private int status(String subject, String uri, MediaType accept) {
        EntityExchangeResult<String> result = this.client.get().uri(uri).accept(accept)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, subject))
                .exchange().expectBody(String.class).returnResult();
        return result.getStatus().value();
    }

    @Test
    @DisplayName("sans affectation : ni les usages ni les coûts, du locataire comme d'un projet — 403")
    void aMemberWithoutRightReadsNothing() {
        assertThat(status("sub-c", "/api/v1/usages", USAGE)).isEqualTo(403);
        assertThat(status("sub-c", "/api/v1/usages?for=project&project=" + PROJECT, USAGE)).isEqualTo(403);
        assertThat(status("sub-c", "/api/v1/costs", COSTS)).isEqualTo(403);
        assertThat(status("sub-c", "/api/v1/costs?for=project&project=" + PROJECT, COSTS)).isEqualTo(403);
    }

    @Test
    @DisplayName("qui lit un projet (Project Reader) lit ses usages et ses coûts, pas ceux du locataire")
    void aProjectReaderReadsThatProjectOnly() {
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('" + this.caroleReadsTheProject + "', '" + FullContext.TENANT_A + "', '" + PROJECT_READER + "', 'c7-user-c', 'user', '"
                + PROJECT + "', 'project', now(), now())");
        assertThat(status("sub-c", "/api/v1/usages?for=project&project=" + PROJECT, USAGE)).isEqualTo(200);
        assertThat(status("sub-c", "/api/v1/costs?for=project&project=" + PROJECT, COSTS)).isEqualTo(200);
        assertThat(status("sub-c", "/api/v1/usages", USAGE)).as("pas le locataire entier").isEqualTo(403);
        assertThat(status("sub-c", "/api/v1/costs", COSTS)).as("pas le locataire entier").isEqualTo(403);
    }

    @Test
    @DisplayName("le Tenant Administrator lit les usages et les coûts du locataire et de ses projets")
    void theTenantAdministratorReadsAll() {
        assertThat(status("sub-a", "/api/v1/usages", USAGE)).isEqualTo(200);
        assertThat(status("sub-a", "/api/v1/usages?for=project&project=" + PROJECT, USAGE)).isEqualTo(200);
        assertThat(status("sub-a", "/api/v1/costs", COSTS)).isEqualTo(200);
        assertThat(status("sub-a", "/api/v1/costs?for=project&project=" + PROJECT, COSTS)).isEqualTo(200);
    }
}

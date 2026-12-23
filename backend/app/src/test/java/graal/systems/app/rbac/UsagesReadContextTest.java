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
 * Usages and costs (2026-10-05, MEDIUM debt from the sweep of reads): any member could read the billing of
 * all the tenant's projects. From now on the whole tenant for /tenant/admin; a resource (project, job,
 * workflow) for whoever can read it, or the tenant administrator. Otherwise: 403.
 */
class UsagesReadContextTest extends FullContextTest {

    static final MediaType USAGE = MediaType.parseMediaType("application/vnd.graal.systems.v1.usage+json");
    static final MediaType COSTS = MediaType.parseMediaType("application/vnd.graal.systems.v1.costs+json");
    static final String PROJECT = "c7-project-a";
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
        assertThat(RealResources.purge()).as("sweep rows not removed").isEmpty();
    }

    private int status(String subject, String uri, MediaType accept) {
        EntityExchangeResult<String> result = this.client.get().uri(uri).accept(accept)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, subject))
                .exchange().expectBody(String.class).returnResult();
        return result.getStatus().value();
    }

    @Test
    @DisplayName("without an assignment: neither usage nor costs, of the tenant as of a project — 403")
    void aMemberWithoutRightReadsNothing() {
        assertThat(status("sub-c", "/api/v1/usages", USAGE)).isEqualTo(403);
        assertThat(status("sub-c", "/api/v1/usages?for=project&project=" + PROJECT, USAGE)).isEqualTo(403);
        assertThat(status("sub-c", "/api/v1/costs", COSTS)).isEqualTo(403);
        assertThat(status("sub-c", "/api/v1/costs?for=project&project=" + PROJECT, COSTS)).isEqualTo(403);
    }

    @Test
    @DisplayName("whoever reads a project (Project Reader) reads its usage and costs, not the tenant's")
    void aProjectReaderReadsThatProjectOnly() {
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('" + this.caroleReadsTheProject + "', '" + FullContext.TENANT_A + "', '" + PROJECT_READER + "', 'c7-user-c', 'user', '"
                + PROJECT + "', 'project', now(), now())");
        assertThat(status("sub-c", "/api/v1/usages?for=project&project=" + PROJECT, USAGE)).isEqualTo(200);
        assertThat(status("sub-c", "/api/v1/costs?for=project&project=" + PROJECT, COSTS)).isEqualTo(200);
        assertThat(status("sub-c", "/api/v1/usages", USAGE)).as("not the whole tenant").isEqualTo(403);
        assertThat(status("sub-c", "/api/v1/costs", COSTS)).as("not the whole tenant").isEqualTo(403);
    }

    @Test
    @DisplayName("the Tenant Administrator reads the usage and costs of the tenant and of its projects")
    void theTenantAdministratorReadsAll() {
        assertThat(status("sub-a", "/api/v1/usages", USAGE)).isEqualTo(200);
        assertThat(status("sub-a", "/api/v1/usages?for=project&project=" + PROJECT, USAGE)).isEqualTo(200);
        assertThat(status("sub-a", "/api/v1/costs", COSTS)).isEqualTo(200);
        assertThat(status("sub-a", "/api/v1/costs?for=project&project=" + PROJECT, COSTS)).isEqualTo(200);
    }
}

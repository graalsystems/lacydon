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

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The permissions map (2026-10-05): any member read ALL the tenant's assignments (who has which role
 * on what). From now on: the global list at /tenant/admin; the full assignments of a resource to whoever can
 * share it (/project/grant: the Project Owner) or at /tenant/admin, otherwise THEIR OWN only.
 */
class AssignmentsReadContextTest extends FullContextTest {

    static final MediaType LIST = MediaType.parseMediaType("application/vnd.graal.systems.v1.roleprincipalassignment+json");
    static final MediaType ASSIGNMENT = MediaType.parseMediaType("application/vnd.graal.systems.v1.assignment+json");
    static final String PROJECT = "c7-project-a";

    private final String caroleOnProject = "ra-carole-" + UUID.randomUUID();
    private final String identityOnProject = "ra-identity-" + UUID.randomUUID();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_iam.role_assignment where id in ('" + this.caroleOnProject + "', '" + this.identityOnProject + "')");
    }

    private void assign(String carolesRole) {
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('" + this.caroleOnProject + "', '" + FullContext.TENANT_A + "', '" + carolesRole + "', 'c7-user-c', 'user', '" + PROJECT + "', 'project', now(), now()), "
                + "('" + this.identityOnProject + "', '" + FullContext.TENANT_A + "', '0000-0000-0000-0007', '" + FullContext.IDENTITY_A + "', 'client', '" + PROJECT + "', 'project', now(), now())");
    }

    private EntityExchangeResult<String> get(String subject, String uri) {
        // Buffer raised: the map of TENANT_A grows with the tests of the shared context (cf. GraalApplicationContextTest).
        return this.client.mutate().codecs(c -> c.defaultCodecs().maxInMemorySize(4 * 1024 * 1024)).build().get().uri(uri).accept(uri.matches(".*/assignments/[^?]+$") ? ASSIGNMENT : LIST)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, subject))
                .exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("the Project Owner (who can share) sees all the assignments of the project")
    void anOwnerSeesTheWholeProjectMap() {
        assign("0000-0000-0000-0004");
        EntityExchangeResult<String> r = get("sub-c", "/api/v1/assignments?resource_type=project&resource_id=" + PROJECT);
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(r.getResponseBody()).contains(this.caroleOnProject).contains(this.identityOnProject);
    }

    @Test
    @DisplayName("a Project Reader (who cannot share) sees only THEIR assignments there")
    void aReaderSeesOnlyHisOwn() {
        assign("0000-0000-0000-0007");
        EntityExchangeResult<String> r = get("sub-c", "/api/v1/assignments?resource_type=project&resource_id=" + PROJECT);
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(r.getResponseBody()).contains(this.caroleOnProject).doesNotContain(this.identityOnProject);
        assertThat(get("sub-c", "/api/v1/assignments/" + this.caroleOnProject).getStatus().value()).as("their own").isEqualTo(200);
        assertThat(get("sub-c", "/api/v1/assignments/" + this.identityOnProject).getStatus().value()).as("another one's").isEqualTo(404);
    }

    @Test
    @DisplayName("the global list: 403 for a member, 200 for the Tenant Administrator")
    void theGlobalMapIsForTheTenantAdministrator() {
        assign("0000-0000-0000-0004");
        assertThat(get("sub-c", "/api/v1/assignments").getStatus().value()).isEqualTo(403);
        EntityExchangeResult<String> admin = get("sub-a", "/api/v1/assignments");
        assertThat(admin.getStatus().value()).as(admin.getResponseBody()).isEqualTo(200);
        assertThat(admin.getResponseBody()).contains(this.caroleOnProject).contains(this.identityOnProject);
    }
}

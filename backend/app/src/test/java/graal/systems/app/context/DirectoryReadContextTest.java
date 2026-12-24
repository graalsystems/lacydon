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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The tenant directory ({@code GET /users}, {@code /users/{id}}, {@code /groups},
 * {@code /groups/{id}}) is read under {@code /user/read} — or {@code /group/read} for groups — on
 * the tenant (2026-10-03). Before, any token of the tenant read it, including a job identity.
 */
class DirectoryReadContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final MediaType USER = MediaType.parseMediaType("application/vnd.graal.systems.v1.user+json");
    static final MediaType GROUP = MediaType.parseMediaType("application/vnd.graal.systems.v1.group+json");

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        // dora: Tenant Member (CommonRoles.TENANT_MEMBER, carries /user/read) of tenant A.
        FullContext.sql(
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('c7-user-d', '" + TENANT_A + "', 'sub-d', 'dora', '***************', 'dora@graal.test', false, now(), now()) on conflict do nothing",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('c7-ra-d', '" + TENANT_A + "', '0000-0000-0000-0003', 'c7-user-d', 'user', '" + TENANT_A + "', 'tenant', now(), now()) on conflict do nothing",
                "insert into s_iam.\"group\"(id, tenant_id, name, created, updated, locked) values "
                        + "('c7-group-a', '" + TENANT_A + "', 'group A', now(), now(), false) on conflict do nothing");
    }

    private int get(String token, String uri, MediaType accept) {
        return this.client.get().uri(uri).accept(accept)
                .header("Authorization", "Bearer " + token).header("X-Tenant", TENANT_A)
                .exchange().expectBody(String.class).returnResult().getStatus().value();
    }

    @Test
    @DisplayName("without an assignment: 403 on the directory, except one's own record")
    void withoutAssignmentOnlyOneself() {
        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        assertThat(get(carole, "/api/v1/users", USER)).as("list").isEqualTo(403);
        assertThat(get(carole, "/api/v1/users/c7-user-a", USER)).as("record d'alice").isEqualTo(403);
        assertThat(get(carole, "/api/v1/users/c7-user-c", USER)).as("sa record").isEqualTo(200);
        assertThat(get(carole, "/api/v1/groups", GROUP)).as("groups").isEqualTo(403);
        assertThat(get(carole, "/api/v1/groups/c7-group-a", GROUP)).as("a group").isEqualTo(403);
    }

    @Test
    @DisplayName("Tenant Member (/user/read) and Tenant Administrator read the directory and the groups")
    void membersReadTheDirectory() {
        for (String subject : new String[]{"sub-d", "sub-a"}) {
            String token = FullContext.userToken(FullContext.REALM_A, subject);
            assertThat(get(token, "/api/v1/users", USER)).as("%s: list", subject).isEqualTo(200);
            assertThat(get(token, "/api/v1/users/c7-user-c", USER)).as("%s: carole's record", subject).isEqualTo(200);
            assertThat(get(token, "/api/v1/groups", GROUP)).as("%s: groups", subject).isEqualTo(200);
            assertThat(get(token, "/api/v1/groups/c7-group-a", GROUP)).as("%s: a group", subject).isEqualTo(200);
        }
    }

    /**
     * ADR 0121 §5: the lead of a project (Project Owner, {@code /project/*} hence {@code /project/grant}) reads
     * the directory WITHOUT Tenant Member, directly or through a group; a Project Contributor (no {@code
     * /project/grant}) does not. Nothing else of the tenant opens: the list of its projects remains that of their
     * assignments, another user's record remains closed.
     */
    @Test
    @DisplayName("ADR 0121 §5: a Project Owner without Tenant Member reads /users and /groups (also through a group); a Project Contributor does not")
    void aProjectLeadReadsTheDirectory() {
        FullContext.sql(
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('c7-user-po', '" + TENANT_A + "', 'sub-po', 'scim-lead-paul', '***************', 'scim-lead-paul@graal.test', false, now(), now()), "
                        + "('c7-user-pc', '" + TENANT_A + "', 'sub-pc', 'scim-lead-pia', '***************', 'scim-lead-pia@graal.test', false, now(), now()), "
                        + "('c7-user-pg', '" + TENANT_A + "', 'sub-pg', 'scim-lead-gus', '***************', 'scim-lead-gus@graal.test', false, now(), now()) on conflict do nothing",
                // Paul: Project Owner of project A; Pia: Project Contributor of project A; Gus: member of a Project Owner group.
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('c7-ra-po', '" + TENANT_A + "', '0000-0000-0000-0004', 'c7-user-po', 'user', 'c7-project-a', 'project', now(), now()), "
                        + "('c7-ra-pc', '" + TENANT_A + "', '0000-0000-0000-0005', 'c7-user-pc', 'user', 'c7-project-a', 'project', now(), now()), "
                        + "('c7-ra-pg', '" + TENANT_A + "', '0000-0000-0000-0004', 'c7-group-leads', 'group', 'c7-project-a', 'project', now(), now()) "
                        + "on conflict do nothing",
                "insert into s_iam.\"group\"(id, tenant_id, name, created, updated, locked) values "
                        + "('c7-group-leads', '" + TENANT_A + "', 'leads', now(), now(), false) on conflict do nothing",
                "insert into s_iam.group_member(tenant_id, group_id, user_id, created) values "
                        + "('" + TENANT_A + "', 'c7-group-leads', 'c7-user-pg', now()) on conflict do nothing");
        try {
            leadsReadContributorsDoNot();
        } finally {
            FullContext.sql("delete from s_iam.role_assignment where id in ('c7-ra-po', 'c7-ra-pc', 'c7-ra-pg')",
                    "delete from s_iam.group_member where group_id = 'c7-group-leads'",
                    "delete from s_iam.\"group\" where id = 'c7-group-leads'",
                    "delete from s_iam.\"user\" where id in ('c7-user-po', 'c7-user-pc', 'c7-user-pg')");
        }
    }

    private void leadsReadContributorsDoNot() {
        for (String lead : new String[]{"sub-po", "sub-pg"}) {
            String token = FullContext.userToken(FullContext.REALM_A, lead);
            assertThat(get(token, "/api/v1/users", USER)).as("%s: /users", lead).isEqualTo(200);
            assertThat(get(token, "/api/v1/groups", GROUP)).as("%s: /groups", lead).isEqualTo(200);
            assertThat(get(token, "/api/v1/groups/c7-group-a", GROUP)).as("%s: a group", lead).isEqualTo(200);
            assertThat(get(token, "/api/v1/users/c7-user-c", USER)).as("%s: someone else's record stays closed", lead).isEqualTo(403);
        }
        String body = this.client.get().uri("/api/v1/users").accept(USER)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-po")).header("X-Tenant", TENANT_A)
                .exchange().expectBody(String.class).returnResult().getResponseBody();
        assertThat(body).contains("carole@graal.test");

        String contributor = FullContext.userToken(FullContext.REALM_A, "sub-pc");
        assertThat(get(contributor, "/api/v1/users", USER)).as("contributeur: /users").isEqualTo(403);
        assertThat(get(contributor, "/api/v1/groups", GROUP)).as("contributeur: /groups").isEqualTo(403);
        assertThat(get(contributor, "/api/v1/groups/c7-group-a", GROUP)).as("contributor: a group").isEqualTo(403);
    }

    @Test
    @DisplayName("a machine token without an assignment (a job's identity) no longer reads the directory")
    void aMachineTokenWithoutRoleIsRefused() {
        String machine = FullContext.clientToken(FullContext.REALM_A, "a-job");
        assertThat(get(machine, "/api/v1/users", USER)).isEqualTo(403);
        assertThat(get(machine, "/api/v1/groups", GROUP)).isEqualTo(403);
    }
}

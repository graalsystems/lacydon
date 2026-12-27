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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code GET /permissions}: one reads one's own permissions; those of another principal are read by whoever may see the
 * assignments of the resource ({@code /tenant/admin} or {@code /<type>/grant}, the rule of {@code GET /assignments}),
 * without what it holds on the tenant, told to {@code /tenant/admin} only.
 * {@code GET /users|groups|identities/{id}/roles}: one's own, those of one's groups, or {@code /tenant/admin}.
 */
class PrincipalPermissionsReadContextTest extends FullContextTest {

    static final String TENANT = "pp-tenant";
    static final String REALM = "pp-realm";

    @BeforeEach
    void seed() {
        FullContext.sql(
                "insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) values "
                        + "('" + TENANT + "', 'standard', 'Tenant P', '" + REALM + "', 'free', 'pp@graal.test', 'P', '{}', now(), now()) "
                        + "on conflict do nothing");
        user("pp-admin", "0000-0000-0000-0001", "tenant", TENANT);
        user("pp-owner", "0000-0000-0000-0004", "project", "pp-project");
        user("pp-reader", "0000-0000-0000-0007", "project", "pp-project");
        user("pp-nobody", null, null, null);
        user("pp-elsewhere", "0000-0000-0000-0007", "project", "pp-other-project");
        // Tenant Member reads the record of every account, group and identity of the tenant.
        user("pp-member", "0000-0000-0000-0003", "tenant", TENANT);
        user("pp-grouped", "0000-0000-0000-0003", "tenant", TENANT);
        FullContext.sql(
                "insert into s_iam.\"group\"(id, tenant_id, name, created, updated, locked) values "
                        + "('pp-group', '" + TENANT + "', 'pp-group', now(), now(), false) on conflict do nothing",
                "insert into s_iam.group_member(tenant_id, group_id, user_id, created) values "
                        + "('" + TENANT + "', 'pp-group', 'pp-grouped', now()) on conflict do nothing",
                "insert into s_iam.identity(id, tenant_id, type, name, description, secret, created, updated, labels, metadata, locked) values "
                        + "('pp-robot', '" + TENANT + "', 'internal', 'robot', 'r', 'x', now(), now(), '{}', '{}', false), "
                        + "('pp-other-robot', '" + TENANT + "', 'internal', 'other robot', 'r', 'x', now(), now(), '{}', '{}', false) "
                        + "on conflict do nothing",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('ra-pp-group', '" + TENANT + "', '0000-0000-0000-0007', 'pp-group', 'group', 'pp-project', 'project', now(), now()), "
                        + "('ra-pp-robot', '" + TENANT + "', '0000-0000-0000-0003', 'pp-robot', 'client', '" + TENANT + "', 'tenant', now(), now()), "
                        + "('ra-pp-other-robot', '" + TENANT + "', '0000-0000-0000-0007', 'pp-other-robot', 'client', 'pp-project', 'project', now(), now()) "
                        + "on conflict do nothing");
    }

    private static void user(String id, String role, String type, String resource) {
        FullContext.sql("insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) "
                + "values ('" + id + "', '" + TENANT + "', 'sub-" + id + "', '" + id + "', '***************', '" + id
                + "@graal.test', false, now(), now()) on conflict do nothing");
        if (role != null) {
            FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, "
                    + "resource_type, created, updated) values ('ra-" + id + "', '" + TENANT + "', '" + role + "', '" + id
                    + "', 'user', '" + resource + "', '" + type + "', now(), now()) on conflict do nothing");
        }
    }

    private EntityExchangeResult<String> read(String token, String principalType, String principalId, String type, String id) {
        return this.client.get()
                .uri("/api/v1/permissions?resource_type=" + type + "&resource_id=" + id
                        + "&principal_type=" + principalType + "&principal_id=" + principalId)
                .accept(MediaType.APPLICATION_JSON)
                .header("X-Tenant", TENANT).header("Authorization", "Bearer " + token)
                .exchange().expectBody(String.class).returnResult();
    }

    private static String as(String user) {
        return FullContext.userToken(REALM, "sub-" + user);
    }

    private int status(String who, String principalId, String type, String id) {
        return read(as(who), "user", principalId, type, id).getStatus().value();
    }

    @Test
    @DisplayName("without /tenant/admin or the right to share, the permissions of another principal are refused")
    void anotherPrincipalIsRefused() {
        assertThat(status("pp-nobody", "pp-admin", "tenant", TENANT)).isEqualTo(403);
        assertThat(status("pp-nobody", "pp-owner", "project", "pp-project")).isEqualTo(403);
        assertThat(status("pp-reader", "pp-owner", "project", "pp-project")).isEqualTo(403);
        // the right to share ONE resource says nothing about the tenant, nor about another resource
        assertThat(status("pp-owner", "pp-admin", "tenant", TENANT)).isEqualTo(403);
        assertThat(status("pp-owner", "pp-reader", "project", "pp-other-project")).isEqualTo(403);
        // the same id as another type of principal is not oneself
        assertThat(read(as("pp-nobody"), "client", "pp-nobody", "tenant", TENANT).getStatus().value()).isEqualTo(403);
    }

    @Test
    @DisplayName("oneself, whoever may share the resource and the Tenant Administrator read them")
    void allowedReads() {
        assertThat(status("pp-nobody", "pp-nobody", "tenant", TENANT)).isEqualTo(200);
        assertThat(read(as("pp-reader"), "user", "pp-reader", "project", "pp-project").getResponseBody()).contains("/project/read");
        assertThat(read(as("pp-owner"), "user", "pp-reader", "project", "pp-project").getResponseBody()).contains("/project/read");
        assertThat(read(as("pp-admin"), "user", "pp-reader", "project", "pp-project").getResponseBody()).contains("/project/read");
        // a machine token, which reads its own assignments only
        String machine = FullContext.clientToken(REALM, "pp-robot");
        assertThat(read(machine, "client", "pp-robot", "tenant", TENANT).getStatus().value()).isEqualTo(200);
        assertThat(read(machine, "user", "pp-admin", "tenant", TENANT).getStatus().value()).isEqualTo(403);
    }

    @Test
    @DisplayName("whoever shares one project is not told what another holds on the whole tenant")
    void sharingAProjectDoesNotTellTheRightsOnTheTenant() {
        for (String other : new String[]{"pp-admin", "pp-member"}) {
            EntityExchangeResult<String> told = read(as("pp-owner"), "user", other, "project", "pp-project");
            assertThat(told.getStatus().value()).as(other).isEqualTo(200);
            assertThat(told.getResponseBody()).as(other).isEqualTo("[]");
            // it does apply to the project: the Tenant Administrator reads it there
            assertThat(read(as("pp-admin"), "user", other, "project", "pp-project").getResponseBody()).as(other).isNotEqualTo("[]");
        }
        assertThat(read(as("pp-owner"), "client", "pp-robot", "project", "pp-project").getResponseBody()).isEqualTo("[]");
        assertThat(read(as("pp-owner"), "group", "pp-group", "project", "pp-project").getResponseBody()).contains("/project/read");
        // held on another project: nothing of it here
        assertThat(read(as("pp-owner"), "user", "pp-elsewhere", "project", "pp-project").getResponseBody()).isEqualTo("[]");
    }

    private EntityExchangeResult<String> read(String token, String path) {
        return this.client.get().uri("/api/v1" + path).accept(MediaType.ALL)
                .header("X-Tenant", TENANT).header("Authorization", "Bearer " + token)
                .exchange().expectBody(String.class).returnResult();
    }

    private void refused(String token, String path) {
        EntityExchangeResult<String> response = read(token, path);
        assertThat(response.getStatus().value()).as("%s: %s", path, response.getResponseBody()).isEqualTo(403);
    }

    private void tells(String token, String path, String assignment) {
        EntityExchangeResult<String> response = read(token, path);
        assertThat(response.getStatus().value()).as("%s: %s", path, response.getResponseBody()).isEqualTo(200);
        assertThat(response.getResponseBody()).as(path).contains("\"" + assignment + "\"");
    }

    @Test
    @DisplayName("whoever reads the record of an account, a group or an identity is not told its roles")
    void theRolesOfOthersAreRefused() {
        for (String[] principal : new String[][]{{"/users/pp-owner", "ra-pp-owner"}, {"/groups/pp-group", "ra-pp-group"},
                {"/identities/pp-other-robot", "ra-pp-other-robot"}}) {
            assertThat(read(as("pp-member"), principal[0]).getStatus().value()).as(principal[0]).isEqualTo(200);
            refused(as("pp-member"), principal[0] + "/roles");
            tells(as("pp-admin"), principal[0] + "/roles", principal[1]);
        }
        // whoever may share the project is told of it by resource, not by account
        refused(as("pp-owner"), "/users/pp-reader/roles");
    }

    @Test
    @DisplayName("one reads one's own roles, and those of one's groups")
    void ownRoles() {
        tells(as("pp-member"), "/users/pp-member/roles", "ra-pp-member");
        tells(as("pp-reader"), "/me/roles", "ra-pp-reader");
        assertThat(read(as("pp-nobody"), "/me/roles").getStatus().value()).isEqualTo(200);
        tells(as("pp-grouped"), "/groups/pp-group/roles", "ra-pp-group");
        String machine = FullContext.clientToken(REALM, "pp-robot");
        tells(machine, "/identities/pp-robot/roles", "ra-pp-robot");
        refused(machine, "/identities/pp-other-robot/roles");
        refused(machine, "/users/pp-owner/roles");
    }

    @Test
    @DisplayName("a record that does not exist for the caller is a 404, not an empty answer")
    void noRecordIsA404() {
        for (String path : new String[]{"/users/pp-unknown/roles", "/identities/pp-unknown/roles", "/groups/pp-unknown/roles"}) {
            assertThat(read(as("pp-admin"), path).getStatus().value()).as(path).isEqualTo(404);
        }
        // the record of an identity one may not read does not exist either
        assertThat(read(as("pp-nobody"), "/identities/pp-robot/roles").getStatus().value()).isEqualTo(404);
    }
}

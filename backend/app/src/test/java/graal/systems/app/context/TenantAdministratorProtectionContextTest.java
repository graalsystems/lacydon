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
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tenant Privileged manages the users and the service identities ({@code /user/*}, {@code /identity/*}), not those that
 * administer the tenant: changing, deleting or re-keying one of them would be taking its place.
 */
class TenantAdministratorProtectionContextTest extends FullContextTest {

    static final String TENANT = "ad-tenant";
    static final String REALM = "ad-realm";
    static final MediaType USER = MediaType.parseMediaType("application/vnd.graal.systems.v1.user+json");
    static final MediaType IDENTITY = MediaType.parseMediaType("application/vnd.graal.systems.v1.identity+json");
    static final MediaType APPLICATION = MediaType.parseMediaType("application/vnd.graal.systems.v1.application+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");
    static final String REFUSAL = "PRINCIPAL_ADMINISTERS_TENANT";

    private String run;

    @BeforeEach
    void seed() {
        this.run = UUID.randomUUID().toString().substring(0, 8);
        FullContext.sql(
                "insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) values "
                        + "('" + TENANT + "', 'standard', 'Tenant Adm', '" + REALM + "', 'free', 'ad@graal.test', 'Adm', '{}', now(), now()) "
                        + "on conflict do nothing");
        user("privileged");
        assign("privileged", "0000-0000-0000-0002", "user");
        user("admin");
        assign("admin", "0000-0000-0000-0001", "user");
        user("bygroup");
        user("person");
        FullContext.sql("insert into s_iam.\"group\"(id, tenant_id, name, locked, created, updated) values ('" + id("admins") + "', '" + TENANT
                        + "', '" + id("admins") + "', false, now(), now())",
                "insert into s_iam.group_member(tenant_id, group_id, user_id, created) values ('" + TENANT + "', '" + id("admins")
                        + "', '" + id("bygroup") + "', now())");
        assign("admins", "0000-0000-0000-0001", "group");
        identity("robot-admin");
        assign("robot-admin", "0000-0000-0000-0001", "client");
        identity("robot");
        application("tool-admin");
        assign("tool-admin", "0000-0000-0000-0001", "client");
        application("tool");
        user("janitor");
        FullContext.sql("insert into s_iam.role(id, tenant_id, name, type, created, updated) values ('" + id("janitors") + "', '" + TENANT
                        + "', '" + id("janitors") + "', 'custom', now(), now())",
                "insert into s_iam.permission(id, role_id, permission) values ('" + id("janitors") + "', '" + id("janitors")
                        + "', '/application/*')");
        assign("janitor", id("janitors"), "user");
    }

    private String id(String name) {
        return name + "-" + this.run;
    }

    private void user(String name) {
        FullContext.sql("insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) "
                + "values ('" + id(name) + "', '" + TENANT + "', " + (Set.of("privileged", "admin", "janitor").contains(name)
                ? "'sub-" + id(name) + "'" : "''") + ", '" + id(name) + "', '***************', '" + id(name)
                + "@graal.test', false, now(), now())");
    }

    private void identity(String name) {
        FullContext.sql("insert into s_iam.identity(id, tenant_id, type, name, description, secret, created, updated, labels, "
                + "metadata, locked) values ('" + id(name) + "', '" + TENANT + "', 'internal', '" + id(name)
                + "', 'd', 'x', now(), now(), '{}', '{}', false)");
    }

    private void application(String name) {
        FullContext.sql("insert into s_iam.application(id, tenant_id, user_id, remote_application_id, name, description, created, "
                + "updated) values ('" + id(name) + "', '" + TENANT + "', '" + id("person") + "', '" + id(name) + "', '" + id(name)
                + "', 'd', now(), now())");
    }

    private void assign(String principal, String role, String type) {
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, "
                + "resource_type, created, updated) values ('ra-" + id(principal) + "', '" + TENANT + "', '" + role + "', '"
                + id(principal) + "', '" + type + "', '" + TENANT + "', 'tenant', now(), now())");
    }

    private EntityExchangeResult<String> call(String who, HttpMethod method, String uri, MediaType type, String patch) {
        var spec = this.client.method(method).uri("/api/v1" + uri).accept(type)
                .header("X-Tenant", TENANT)
                .header("Authorization", "Bearer " + FullContext.userToken(REALM, "sub-" + id(who)));
        var sent = patch == null ? spec : spec.contentType(PATCH).bodyValue(patch);
        return sent.exchange().expectBody(String.class).returnResult();
    }

    private static String replace(String path, String value) {
        return "[{\"op\":\"replace\",\"path\":\"/" + path + "\",\"value\":\"" + value + "\"}]";
    }

    private EntityExchangeResult<String> patchUser(String who, String target, String path, String value) {
        return call(who, HttpMethod.PATCH, "/users/" + id(target), USER, replace(path, value));
    }

    private EntityExchangeResult<String> patchIdentity(String who, String target, String path, String value) {
        return call(who, HttpMethod.PATCH, "/identities/" + id(target), IDENTITY, replace(path, value));
    }

    private static void refused(EntityExchangeResult<String> result) {
        assertThat(result.getStatus().value()).as(result.getResponseBody()).isEqualTo(403);
        assertThat(result.getResponseBody()).contains(REFUSAL);
    }

    private String column(String table, String name, String column) {
        return FullContext.queryString("select " + column + " from s_iam." + table + " where id = '" + id(name) + "'");
    }

    @Test
    @DisplayName("Tenant Privileged neither changes nor deletes an administrator, direct or through a group")
    void administratorsAreProtected() {
        for (String target : new String[]{"admin", "bygroup"}) {
            refused(patchUser("privileged", target, "email", "mine@graal.test"));
            refused(call("privileged", HttpMethod.DELETE, "/users/" + id(target), USER, null));
            assertThat(column("\"user\"", target, "email")).isEqualTo(id(target) + "@graal.test");
        }
        refused(patchIdentity("privileged", "robot-admin", "description", "mine"));
        refused(call("privileged", HttpMethod.POST, "/identities/" + id("robot-admin") + "/secret", IDENTITY, null));
        refused(call("privileged", HttpMethod.DELETE, "/identities/" + id("robot-admin"), IDENTITY, null));
        assertThat(column("identity", "robot-admin", "description")).isEqualTo("d");
    }

    @Test
    @DisplayName("who may delete applications does not delete one that administers the organization")
    void applicationsAreProtected() {
        refused(call("janitor", HttpMethod.DELETE, "/applications/" + id("tool-admin"), APPLICATION, null));
        assertThat(column("application", "tool-admin", "description")).isEqualTo("d");
        // the identity server of this test answers nothing: what matters is that no right is missing
        assertThat(call("janitor", HttpMethod.DELETE, "/applications/" + id("tool"), APPLICATION, null).getStatus().value())
                .isNotEqualTo(403);
        assertThat(call("admin", HttpMethod.DELETE, "/applications/" + id("tool-admin"), APPLICATION, null).getStatus().value())
                .isNotEqualTo(403);
    }

    @Test
    @DisplayName("ordinary users and identities stay theirs to manage, and an administrator's display name too")
    void ordinaryPrincipalsAreNot() {
        EntityExchangeResult<String> email = patchUser("privileged", "person", "email", "new-" + this.run + "@graal.test");
        assertThat(email.getStatus().value()).as(email.getResponseBody()).isEqualTo(200);
        assertThat(patchIdentity("privileged", "robot", "description", "new").getStatus().value()).isEqualTo(200);
        assertThat(patchUser("privileged", "bygroup", "firstname", "Renamed").getStatus().value()).isEqualTo(200);
        // the identity server of this test answers nothing: what matters is that no right is missing
        for (EntityExchangeResult<String> result : java.util.List.of(
                // one's own display name, written to the identity server first
                patchUser("privileged", "privileged", "firstname", "Me"),
                call("privileged", HttpMethod.POST, "/identities/" + id("robot") + "/secret", IDENTITY, null),
                call("privileged", HttpMethod.DELETE, "/identities/" + id("robot"), IDENTITY, null),
                call("privileged", HttpMethod.DELETE, "/users/" + id("person"), USER, null))) {
            assertThat(result.getStatus().value()).isNotEqualTo(403);
        }
    }

    @Test
    @DisplayName("a Tenant Administrator does all of it to another administrator")
    void administratorsManageAdministrators() {
        assertThat(patchUser("admin", "bygroup", "email", "other-" + this.run + "@graal.test").getStatus().value()).isEqualTo(200);
        assertThat(patchIdentity("admin", "robot-admin", "description", "new").getStatus().value()).isEqualTo(200);
        for (EntityExchangeResult<String> result : java.util.List.of(
                call("admin", HttpMethod.POST, "/identities/" + id("robot-admin") + "/secret", IDENTITY, null),
                call("admin", HttpMethod.DELETE, "/identities/" + id("robot-admin"), IDENTITY, null),
                call("admin", HttpMethod.DELETE, "/users/" + id("bygroup"), USER, null))) {
            assertThat(result.getStatus().value()).isNotEqualTo(403);
        }
    }
}

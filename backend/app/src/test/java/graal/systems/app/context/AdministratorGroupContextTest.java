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
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code /group/*} manages the groups, not the membership of those that administer the tenant. */
class AdministratorGroupContextTest extends FullContextTest {

    static final String TENANT = FullContext.TENANT_A;
    static final String ROLE = "c8-group-manager-role";

    private String run;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        this.run = UUID.randomUUID().toString().substring(0, 8);
        FullContext.sql("insert into s_iam.role(id, type, name, description, created, updated, metadata) values ('" + ROLE
                        + "', 'internal', 'c8 group manager', 'test', now(), now(), '{}') on conflict do nothing",
                "insert into s_iam.permission(id, role_id, permission) values ('c8-group-all', '" + ROLE + "', '/group/*') on conflict do nothing",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values ('"
                        + id("manager") + "', '" + TENANT + "', 'sub-" + id("manager") + "', '" + id("manager") + "', '***************', '"
                        + id("manager") + "@graal.test', false, now(), now())");
        assign(id("manager"), ROLE, "user");
        group("admins");
        assign(id("admins"), "0000-0000-0000-0001", "group");
        group("plain");
        FullContext.sql("insert into s_iam.group_member(tenant_id, group_id, user_id, created) values ('" + TENANT + "', '" + id("admins")
                + "', 'c7-user-a', now())");
    }

    /** The database is shared with the other contexts: no administrator of the tenant may stay. */
    @AfterEach
    void leaveNoAdministrator() {
        FullContext.sql("delete from s_iam.role_assignment where tenant_id = '" + TENANT + "' and principal_id like 'c8g-%-" + this.run + "'");
    }

    private String id(String name) {
        return "c8g-" + name + "-" + this.run;
    }

    private void group(String name) {
        FullContext.sql("insert into s_iam.\"group\"(id, tenant_id, name, locked, created, updated) values ('" + id(name) + "', '" + TENANT
                + "', '" + id(name) + "', false, now(), now())");
    }

    private void assign(String principal, String role, String type) {
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, "
                + "created, updated) values ('ra-" + UUID.randomUUID() + "', '" + TENANT + "', '" + role + "', '" + principal + "', '" + type
                + "', '" + TENANT + "', 'tenant', now(), now())");
    }

    private EntityExchangeResult<String> call(String subject, HttpMethod method, String uri) {
        return this.client.method(method).uri("/api/v1/groups/" + uri).accept(MediaType.ALL)
                .header("X-Tenant", TENANT).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, subject))
                .exchange().expectBody(String.class).returnResult();
    }

    private String members(String group) {
        return FullContext.queryString("select count(*) from s_iam.group_member where group_id = '" + id(group) + "'");
    }

    @Test
    @DisplayName("/group/* neither joins, empties nor deletes a group that administers the tenant")
    void theAdministrators() {
        String manager = "sub-" + id("manager");
        for (EntityExchangeResult<String> result : java.util.List.of(
                call(manager, HttpMethod.PUT, id("admins") + "/users/" + id("manager")),
                call(manager, HttpMethod.DELETE, id("admins") + "/users/c7-user-a"),
                call(manager, HttpMethod.DELETE, id("admins")))) {
            assertThat(result.getStatus().value()).as(result.getResponseBody()).isEqualTo(403);
            assertThat(result.getResponseBody()).contains("PRINCIPAL_ADMINISTERS_TENANT");
        }
        assertThat(members("admins")).isEqualTo("1");
    }

    @Test
    @DisplayName("an ordinary group stays theirs, and a Tenant Administrator manages the administering one")
    void theOthers() {
        String manager = "sub-" + id("manager");
        assertThat(call(manager, HttpMethod.PUT, id("plain") + "/users/" + id("manager")).getStatus().value()).isEqualTo(204);
        assertThat(call(manager, HttpMethod.DELETE, id("plain") + "/users/" + id("manager")).getStatus().is2xxSuccessful()).isTrue();
        assertThat(call(manager, HttpMethod.DELETE, id("plain")).getStatus().value()).isEqualTo(202);
        assertThat(call("sub-a", HttpMethod.PUT, id("admins") + "/users/" + id("manager")).getStatus().value()).isEqualTo(204);
        assertThat(call("sub-a", HttpMethod.DELETE, id("admins") + "/users/" + id("manager")).getStatus().is2xxSuccessful()).isTrue();
        assertThat(call("sub-a", HttpMethod.DELETE, id("admins")).getStatus().value()).isEqualTo(202);
    }
}

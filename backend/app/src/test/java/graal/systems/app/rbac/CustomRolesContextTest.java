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
import graal.systems.iam.domain.PermissionCatalogue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A custom role carries permissions of the catalogue: it opens those actions and no other, its author can give
 * nothing they do not hold, and the built-in roles stay as shipped.
 */
class CustomRolesContextTest extends FullContextTest {

    private static final String TENANT = FullContext.TENANT_A;
    private static final String ADMIN = "sub-a";
    private static final String HOLDER = "sub-cr-holder";
    /** Holds a role that may write roles, with nothing else. */
    private static final String AUTHOR = "sub-cr-author";
    private static final String MEMBER = "sub-cr-member";
    private static final String PROJECT_READER = "0000-0000-0000-0007";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql(
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('cr-holder', '" + TENANT + "', '" + HOLDER + "', 'cr-holder', '***************', 'cr-holder@graal.test', false, now(), now()), "
                        + "('cr-author', '" + TENANT + "', '" + AUTHOR + "', 'cr-author', '***************', 'cr-author@graal.test', false, now(), now()), "
                        + "('cr-member', '" + TENANT + "', '" + MEMBER + "', 'cr-member', '***************', 'cr-member@graal.test', false, now(), now()) "
                        + "on conflict do nothing",
                "insert into s_iam.role(id, tenant_id, name, type, created, updated) values "
                        + "('cr-role-writer', '" + TENANT + "', 'cr-role-writer', 'custom', now(), now()) on conflict do nothing",
                "insert into s_iam.permission(id, role_id, permission) values "
                        + "('cr-p-1', 'cr-role-writer', '/tenant/admin'), ('cr-p-2', 'cr-role-writer', '/role/create'), "
                        + "('cr-p-3', 'cr-role-writer', '/role/edit'), ('cr-p-4', 'cr-role-writer', '/catalog/edit') "
                        + "on conflict do nothing",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('cr-ra-author', '" + TENANT + "', 'cr-role-writer', 'cr-author', 'user', '" + TENANT + "', 'tenant', now(), now()) "
                        + "on conflict do nothing",
                // A secret counts against a quota; the context is shared, hence the high limit.
                "insert into s_system.quota(id, tenant_id, key, level, scope, name, description, sku, \"limit\") values "
                        + "('cr-secrets', '" + TENANT + "', 'secrets.max', 'tenant', 'tenant', 'Secrets', 'cr', null, 100000) "
                        + "on conflict do nothing");
    }

    @AfterEach
    void clean() {
        String custom = "select id from s_iam.role where tenant_id = '" + TENANT + "' and name like 'cr-%'";
        FullContext.sql(
                "delete from s_iam.role_assignment where role_id in (" + custom + ") or principal_id like 'cr-%'",
                "delete from s_iam.permission where role_id in (" + custom + ")",
                "delete from s_iam.role where tenant_id = '" + TENANT + "' and name like 'cr-%'",
                "delete from s_meta.glossary_term where tenant_id = '" + TENANT + "' and name like 'cr-%'",
                "delete from s_system.secret where tenant_id = '" + TENANT + "' and name like 'cr-%'");
    }

    // --- requests ------------------------------------------------------------------------------

    private EntityExchangeResult<String> call(HttpMethod method, String subject, String path, String resource, String body) {
        MediaType content = resource == null ? MediaType.APPLICATION_JSON
                : MediaType.parseMediaType("application/vnd.graal.systems.v1." + resource + "+json");
        var spec = this.client.method(method).uri("/api/v1" + path)
                .accept(MediaType.ALL)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, subject))
                .header("X-Tenant", TENANT);
        return (body == null ? spec : spec.contentType(content).bodyValue(body))
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> createRole(String subject, String name, String... permissions) {
        return call(HttpMethod.POST, subject, "/roles", "role",
                "{\"name\":\"" + name + "\",\"permissions\":" + JSON.writeValueAsString(permissions) + "}");
    }

    private EntityExchangeResult<String> replace(String subject, String roleId, String... permissions) {
        return call(HttpMethod.PUT, subject, "/roles/" + roleId + "/permissions", null, JSON.writeValueAsString(permissions));
    }

    private static int status(EntityExchangeResult<String> response) {
        return response.getStatus().value();
    }

    private static JsonNode body(EntityExchangeResult<String> response) {
        return JSON.readTree(response.getResponseBody());
    }

    private List<String> strings(String subject, String path) {
        EntityExchangeResult<String> response = call(HttpMethod.GET, subject, path, null, null);
        assertThat(status(response)).as(response.getResponseBody()).isEqualTo(200);
        List<String> values = new ArrayList<>();
        body(response).forEach(n -> values.add(n.asString()));
        return values;
    }

    private void assign(String roleId, String userId) {
        EntityExchangeResult<String> response = call(HttpMethod.POST, ADMIN, "/assignments", "assignment",
                "{\"role_id\":\"" + roleId + "\",\"principal_type\":\"user\",\"principal_id\":\"" + userId
                        + "\",\"resource_type\":\"tenant\",\"resource_id\":\"" + TENANT + "\"}");
        assertThat(status(response)).as(response.getResponseBody()).isIn(200, 201);
    }

    private List<String> mine(String subject, String userId) {
        return strings(subject, "/permissions?resource_type=tenant&resource_id=" + TENANT
                + "&principal_type=user&principal_id=" + userId);
    }

    private int createTerm(String subject) {
        return status(call(HttpMethod.POST, subject, "/glossary/terms", null, "{\"name\":\"cr-" + UUID.randomUUID() + "\"}"));
    }

    private int createSecret(String subject) {
        EntityExchangeResult<String> response = call(HttpMethod.POST, subject, "/secrets", "secret",
                "{\"name\":\"cr-" + UUID.randomUUID() + "\",\"data\":\"eHh4eHh4eHg=\"}");
        if (status(response) >= 400 && status(response) != 403) {
            throw new AssertionError(response.getResponseBody());
        }
        return status(response);
    }

    private static int rows(String sql) {
        return Integer.parseInt(FullContext.queryString("select count(*)::text from " + sql));
    }

    // --- tests ---------------------------------------------------------------------------------

    @Test
    @DisplayName("a role with two permissions opens these two actions and nothing else, and a change applies at once")
    void twoPermissionsOpenTwoActions() {
        EntityExchangeResult<String> created = createRole(ADMIN, "cr-two", "/catalog/edit", "/secret/create");
        assertThat(status(created)).as(created.getResponseBody()).isIn(200, 201);
        String role = body(created).path("id").asString();
        assertThat(strings(ADMIN, "/roles/" + role + "/permissions"))
                .containsExactlyInAnyOrder("/catalog/edit", "/secret/create");

        assertThat(createTerm(HOLDER)).isEqualTo(403);
        assertThat(createSecret(HOLDER)).isEqualTo(403);
        assign(role, "cr-holder");

        assertThat(mine(HOLDER, "cr-holder")).containsExactlyInAnyOrder("/catalog/edit", "/secret/create");
        assertThat(createTerm(HOLDER)).isEqualTo(201);
        assertThat(createSecret(HOLDER)).isEqualTo(201);
        for (String permission : PermissionCatalogue.permissions()) {
            EntityExchangeResult<String> may = call(HttpMethod.GET, HOLDER, "/permissions?metadata&resource_type=tenant&resource_id="
                    + TENANT + "&permission=" + permission, null, null);
            assertThat(may.getResponseBody()).as(permission)
                    .isEqualTo(String.valueOf(permission.equals("/catalog/edit") || permission.equals("/secret/create")));
        }
        assertThat(status(createRole(HOLDER, "cr-nope"))).isEqualTo(403);
        assertThat(status(call(HttpMethod.GET, HOLDER, "/assignments", null, null))).isEqualTo(403);

        EntityExchangeResult<String> replaced = replace(ADMIN, role, "/catalog/edit");
        assertThat(status(replaced)).as(replaced.getResponseBody()).isEqualTo(200);
        assertThat(mine(HOLDER, "cr-holder")).containsExactly("/catalog/edit");
        assertThat(createSecret(HOLDER)).isEqualTo(403);
        assertThat(createTerm(HOLDER)).isEqualTo(201);
        assertThat(rows("s_iam.audit_action where tenant_id = '" + TENANT + "' and method = 'PUT' and path = '/api/v1/roles/"
                + role + "/permissions' and result = 'ALLOWED' and principal_id = 'c7-user-a'")).isEqualTo(1);

        assertThat(status(call(HttpMethod.DELETE, ADMIN, "/roles/" + role, null, null))).isEqualTo(202);
        assertThat(rows("s_iam.permission where role_id = '" + role + "'")).isZero();
        assertThat(createTerm(HOLDER)).isEqualTo(403);
    }

    @Test
    @DisplayName("an author gives only what they hold themselves")
    void noEscalation() {
        EntityExchangeResult<String> refused = createRole(AUTHOR, "cr-escalation", "/catalog/edit", "/secret/read");
        assertThat(status(refused)).as(refused.getResponseBody()).isEqualTo(403);
        assertThat(refused.getResponseBody()).contains("/secret/read");
        assertThat(rows("s_iam.role where name = 'cr-escalation'")).isZero();

        EntityExchangeResult<String> held = createRole(AUTHOR, "cr-held", "/catalog/edit");
        assertThat(status(held)).as(held.getResponseBody()).isIn(200, 201);
        String role = body(held).path("id").asString();
        assertThat(status(replace(AUTHOR, role, "/catalog/edit", "/secret/read"))).isEqualTo(403);
        assertThat(strings(ADMIN, "/roles/" + role + "/permissions")).containsExactly("/catalog/edit");
    }

    @Test
    @DisplayName("wildcards, administration and platform permissions are not offered")
    void outsideTheCatalogue() {
        for (String permission : List.of("/*", "/secret/*", "/tenant/admin", "/tenant/grant", "/tenant/create",
                "/usage/create", "/role/create", "/role/delete", "/group/grant", "/identity-provider/edit",
                "/nothing/at-all")) {
            EntityExchangeResult<String> refused = createRole(ADMIN, "cr-outside", permission);
            assertThat(status(refused)).as(permission + " " + refused.getResponseBody()).isEqualTo(400);
            assertThat(refused.getResponseBody()).contains("UNKNOWN_PERMISSION");
        }
        assertThat(rows("s_iam.role where name = 'cr-outside'")).isZero();
        assertThat(strings(ADMIN, "/permissions/catalog")).isEqualTo(PermissionCatalogue.permissions());
    }

    @Test
    @DisplayName("built-in roles are read-only, and writing or listing needs the right before the body is read")
    void whoMayWrite() {
        int before = rows("s_iam.permission where role_id = '" + PROJECT_READER + "'");
        EntityExchangeResult<String> builtIn = replace(ADMIN, PROJECT_READER, "/job/read");
        assertThat(status(builtIn)).as(builtIn.getResponseBody()).isEqualTo(400);
        assertThat(builtIn.getResponseBody()).contains("ROLE_READ_ONLY");
        assertThat(rows("s_iam.permission where role_id = '" + PROJECT_READER + "'")).isEqualTo(before);
        assertThat(status(replace(ADMIN, "no-such-role"))).isEqualTo(404);

        assertThat(status(replace(MEMBER, PROJECT_READER, "/job/read"))).isEqualTo(403);
        assertThat(status(call(HttpMethod.PUT, MEMBER, "/roles/" + PROJECT_READER + "/permissions", null, "{}"))).isEqualTo(403);
        assertThat(status(createRole(MEMBER, "cr-nope", "/nothing/at-all"))).isEqualTo(403);
        assertThat(status(call(HttpMethod.GET, MEMBER, "/permissions/catalog", null, null))).isEqualTo(403);
    }
}

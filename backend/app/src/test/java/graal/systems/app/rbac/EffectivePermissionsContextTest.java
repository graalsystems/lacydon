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
import graal.systems.security.rbac.Scope;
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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the API says a caller may do, against what it lets them do, on the same rows of an ordinary tenant:
 * {@code GET /permissions} and the groups of the user, the assignments of a machine token.
 */
class EffectivePermissionsContextTest extends FullContextTest {

    private static final String TENANT = FullContext.TENANT_A;
    private static final String PROJECT = "c7-project-a";
    private static final String IDENTITY = FullContext.IDENTITY_A;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql(
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('ep-grp', '" + TENANT + "', 'sub-ep-grp', 'ep-grp', '***************', 'ep-grp@graal.test', false, now(), now()) "
                        + "on conflict do nothing",
                "insert into s_iam.\"group\"(id, tenant_id, name, created, updated, locked) values "
                        + "('ep-group', '" + TENANT + "', 'ep-group', now(), now(), false) on conflict do nothing",
                "insert into s_iam.group_member(tenant_id, group_id, user_id, created) values "
                        + "('" + TENANT + "', 'ep-group', 'ep-grp', now()) on conflict do nothing",
                // Project Reader on one project and Data Engineer on the tenant, both carried by the GROUP only.
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('ep-ra-grp-p', '" + TENANT + "', '0000-0000-0000-0007', 'ep-group', 'group', '" + PROJECT + "', 'project', now(), now()), "
                        + "('ep-ra-grp-t', '" + TENANT + "', '0000-0000-0000-0052', 'ep-group', 'group', '" + TENANT + "', 'tenant', now(), now()), "
                        // A machine token as it is evaluated ('client'), and a row written under 'identity' before.
                        + "('ep-ra-client', '" + TENANT + "', '0000-0000-0000-0007', '" + IDENTITY + "', 'client', '" + PROJECT + "', 'project', now(), now()), "
                        + "('ep-ra-legacy', '" + TENANT + "', '0000-0000-0000-0051', '" + IDENTITY + "', 'identity', '" + IDENTITY + "', 'identity', now(), now()) "
                        + "on conflict do nothing");
    }

    @AfterEach
    void clean() {
        FullContext.sql(
                "delete from s_iam.role_assignment where id like 'ep-%'",
                "delete from s_iam.group_member where group_id = 'ep-group'",
                "delete from s_iam.\"group\" where id = 'ep-group'");
    }

    // --- requests ------------------------------------------------------------------------------

    private EntityExchangeResult<String> call(HttpMethod method, String subject, String path, String resource, String body) {
        MediaType media = resource == null ? MediaType.APPLICATION_JSON
                : MediaType.parseMediaType("application/vnd.graal.systems.v1." + resource + "+json");
        var spec = this.client.method(method).uri("/api/v1" + path).accept(resource == null ? MediaType.ALL : media)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, subject))
                .header("X-Tenant", TENANT);
        return (body == null ? spec : spec.contentType(media).bodyValue(body))
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> get(String subject, String path) {
        return call(HttpMethod.GET, subject, path, null, null);
    }

    private JsonNode ok(EntityExchangeResult<String> response) {
        assertThat(response.getStatus().value()).as(response.getResponseBody()).isEqualTo(200);
        return JSON.readTree(response.getResponseBody());
    }

    private List<String> permissions(String subject, String principalId, String resourceType, String resourceId) {
        List<String> values = new ArrayList<>();
        ok(get(subject, "/permissions?resource_type=" + resourceType + "&resource_id=" + resourceId
                + "&principal_type=user&principal_id=" + principalId)).forEach(n -> values.add(n.asString()));
        return values;
    }

    private boolean may(String subject, Scope scope) {
        return ok(get(subject, "/permissions?metadata&resource_type=" + scope.getType() + "&resource_id=" + scope.getId()
                + "&permission=" + scope.getPermission())).asBoolean();
    }

    /** The console's reading of the patterns ({@code matchesPermission}). */
    private static boolean matches(List<String> patterns, String permission) {
        return patterns.stream().anyMatch(p -> p.equals("*") || p.equals(permission)
                || (p.endsWith("/*") && permission.startsWith(p.substring(0, p.length() - 1))));
    }

    // --- groups --------------------------------------------------------------------------------

    @Test
    @DisplayName("a member whose only rights come from a group sees them, and both reads agree with the enforcement")
    void groupRightsAreTheCallersRights() {
        assertThat(permissions("sub-ep-grp", "ep-grp", "project", PROJECT))
                .contains("/project/read", "/workflow/read", "/stream/create");
        assertThat(permissions("sub-ep-grp", "ep-grp", "tenant", TENANT)).contains("/stream/create");

        for (String[] resource : new String[][]{{"project", PROJECT}, {"tenant", TENANT}}) {
            List<String> listed = permissions("sub-ep-grp", "ep-grp", resource[0], resource[1]);
            for (String permission : List.of("/workflow/read", "/job/edit", "/project/read", "/project/delete",
                    "/stream/create", "/bucket/create", "/secret/read", "/tenant/admin")) {
                assertThat(may("sub-ep-grp", Scope.of(resource[0], resource[1], permission)))
                        .as("%s on %s", permission, resource[0]).isEqualTo(matches(listed, permission));
            }
        }
    }

    @Test
    @DisplayName("asked about someone else, the answer is unchanged: that principal's own assignments")
    void othersKeepTheirDirectAssignments() {
        assertThat(permissions("sub-a", "ep-grp", "project", PROJECT)).isEmpty();
    }

    // --- machine tokens ------------------------------------------------------------------------

    @Test
    @DisplayName("GET /identities/{id}/roles lists the assignments under which the token is checked, and old 'identity' rows")
    void theRolesOfAnIdentity() {
        JsonNode rows = ok(get("sub-a", "/identities/" + IDENTITY + "/roles"));
        List<String> ids = new ArrayList<>();
        rows.forEach(r -> ids.add(r.path("assignment").path("id").asString()));
        assertThat(ids).contains("ep-ra-client", "ep-ra-legacy");
    }
}

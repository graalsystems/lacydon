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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Audit of 2026-10-03: creating and deleting a user or an identity, deleting someone else's
 * application, checked NO permission. Refusals measured BEFORE any call to Keycloak: the row remains.
 */
class PrincipalWritesContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        // eve: user of tenant A, without any assignment; an application belonging to carole.
        FullContext.sql(
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('c7-user-e', '" + TENANT_A + "', 'sub-e', 'eve', '***************', 'eve@graal.test', false, now(), now()) on conflict do nothing",
                "insert into s_iam.application(id, tenant_id, user_id, remote_application_id, name, description, created, updated, metadata) values "
                        + "('c7-app-carole', '" + TENANT_A + "', 'c7-user-c', 'kc-app-carole', 'agent de carole', 'd', now(), now(), '{}') on conflict do nothing");
    }

    /**
     * Cleanup: carole's application and eve must not survive this test. Without it, depending on execution
     * order, {@code ReadsRequireAPermissionTest} saw carole list HER own application
     * ({@code GET /applications → 200}) and counted it as a leak — red in CI on 2026-10-06
     * (graal-api-bjfdr), green locally.
     */
    @AfterEach
    void cleanUp() {
        FullContext.sql("delete from s_iam.application where id = 'c7-app-carole'",
                "delete from s_iam.\"user\" where id = 'c7-user-e'");
    }

    private int call(String method, String uri, String body, String contentType) {
        var spec = this.client.method(org.springframework.http.HttpMethod.valueOf(method)).uri(uri)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-e"))
                .header("X-Tenant", TENANT_A);
        if (body != null) {
            return spec.contentType(MediaType.parseMediaType(contentType)).accept(MediaType.parseMediaType(contentType))
                    .bodyValue(body).exchange().expectBody(String.class).returnResult().getStatus().value();
        }
        return spec.exchange().expectBody(String.class).returnResult().getStatus().value();
    }

    private static String exists(String table, String id) {
        return FullContext.queryString("select count(*)::text from s_iam." + table + " where id = '" + id + "'");
    }

    @Test
    @DisplayName("without the permission: 403 on DELETE /users, /identities, /applications of someone else, and the row remains")
    void deletionsAreGated() {
        assertThat(call("DELETE", "/api/v1/users/c7-user-a", null, null)).as("delete alice").isEqualTo(403);
        assertThat(exists("\"user\"", "c7-user-a")).isEqualTo("1");
        assertThat(call("DELETE", "/api/v1/identities/" + FullContext.IDENTITY_A, null, null)).as("delete a job's identity").isEqualTo(403);
        assertThat(exists("identity", FullContext.IDENTITY_A)).isEqualTo("1");
        assertThat(call("DELETE", "/api/v1/applications/c7-app-carole", null, null)).as("delete l'application de carole").isEqualTo(403);
        assertThat(exists("application", "c7-app-carole")).isEqualTo("1");
    }

    @Test
    @DisplayName("without the permission: 403 on POST /users and POST /identities")
    void creationsAreGated() {
        assertThat(call("POST", "/api/v1/users", "{\"username\":\"intrus\",\"email\":\"intrus@graal.test\",\"password\":\"x\"}",
                "application/vnd.graal.systems.v1.user+json")).isEqualTo(403);
        assertThat(call("POST", "/api/v1/identities", "{\"name\":\"intruse\"}",
                "application/vnd.graal.systems.v1.identity+json")).isEqualTo(403);
    }
}

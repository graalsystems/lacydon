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
 * assignments of the resource ({@code /tenant/admin} or {@code /<type>/grant}, the rule of {@code GET /assignments}).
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
}

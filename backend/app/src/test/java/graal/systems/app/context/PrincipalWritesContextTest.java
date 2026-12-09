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
 * Audit du 2026-10-03 : créer et supprimer un utilisateur ou une identité, supprimer l'application
 * d'un autre, ne vérifiaient AUCUN droit. Refus mesurés AVANT tout appel à Keycloak : la ligne reste.
 */
class PrincipalWritesContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        // eve : utilisatrice du locataire A, sans aucune affectation ; une application appartenant à carole.
        FullContext.sql(
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('c7-user-e', '" + TENANT_A + "', 'sub-e', 'eve', '***************', 'eve@graal.test', false, now(), now()) on conflict do nothing",
                "insert into s_iam.application(id, tenant_id, user_id, remote_application_id, name, description, created, updated, metadata) values "
                        + "('c7-app-carole', '" + TENANT_A + "', 'c7-user-c', 'kc-app-carole', 'agent de carole', 'd', now(), now(), '{}') on conflict do nothing");
    }

    /**
     * Ménage : l'application de carole et eve ne doivent pas survivre à ce test. Sans lui, selon l'ordre
     * d'exécution, {@code ReadsRequireAPermissionTest} voyait carole lister SA propre application
     * ({@code GET /applications → 200}) et la comptait comme une fuite — rouge en CI le 2026-10-06
     * (graal-api-bjfdr), vert en local.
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
    @DisplayName("sans droit : 403 sur DELETE /users, /identities, /applications d'un autre, et la ligne reste")
    void deletionsAreGated() {
        assertThat(call("DELETE", "/api/v1/users/c7-user-a", null, null)).as("supprimer alice").isEqualTo(403);
        assertThat(exists("\"user\"", "c7-user-a")).isEqualTo("1");
        assertThat(call("DELETE", "/api/v1/identities/" + FullContext.IDENTITY_A, null, null)).as("supprimer l'identité d'un job").isEqualTo(403);
        assertThat(exists("identity", FullContext.IDENTITY_A)).isEqualTo("1");
        assertThat(call("DELETE", "/api/v1/applications/c7-app-carole", null, null)).as("supprimer l'application de carole").isEqualTo(403);
        assertThat(exists("application", "c7-app-carole")).isEqualTo("1");
    }

    @Test
    @DisplayName("sans droit : 403 sur POST /users et POST /identities")
    void creationsAreGated() {
        assertThat(call("POST", "/api/v1/users", "{\"username\":\"intrus\",\"email\":\"intrus@graal.test\",\"password\":\"x\"}",
                "application/vnd.graal.systems.v1.user+json")).isEqualTo(403);
        assertThat(call("POST", "/api/v1/identities", "{\"name\":\"intruse\"}",
                "application/vnd.graal.systems.v1.identity+json")).isEqualTo(403);
    }
}

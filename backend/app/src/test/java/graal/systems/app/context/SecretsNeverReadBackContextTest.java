package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SEC-10 (2026-10-06): "never read a value back". Two reads still returned a secret in plain text:
 * {@code GET /secrets/{id}?data} (the opened value, to anyone with /secret/read) and any read of an
 * Application ({@code remote_application_secret}, reread in Keycloak on each {@code GET /applications}).
 */
class SecretsNeverReadBackContextTest extends FullContextTest {

    static final MediaType SECRET = MediaType.parseMediaType("application/vnd.graal.systems.v1.secret+json");
    static final MediaType APPLICATION = MediaType.parseMediaType("application/vnd.graal.systems.v1.application+json");
    static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"");

    private final String value = "test-value-" + UUID.randomUUID();
    private final String application = "sec10-app-" + UUID.randomUUID();
    private String secretId;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql("insert into s_iam.application(id, tenant_id, user_id, remote_application_id, name, description, created, updated) values ('"
                + this.application + "', '" + FullContext.TENANT_A + "', 'c7-user-a', 'kc-" + this.application + "', 'sec10', 'SEC-10', now(), now())");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_iam.application where id = '" + this.application + "'");
        if (this.secretId != null) {
            FullContext.sql("delete from s_iam.role_assignment where resource_id = '" + this.secretId + "'",
                    "delete from s_system.secret where id = '" + this.secretId + "'");
        }
    }

    private String alice() {
        return "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    @Test
    @DisplayName("a created secret cannot be read back: GET /secrets/{id} without the value, ?data → 501 feature_disabled")
    void aSecretValueIsNeverReadBack() {
        EntityExchangeResult<String> created = this.client.post().uri("/api/v1/secrets").contentType(SECRET).accept(SECRET)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", alice())
                .bodyValue("{\"name\":\"sec10\",\"description\":\"SEC-10\",\"data\":\"" + this.value + "\"}")
                .exchange().expectBody(String.class).returnResult();
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        Matcher id = ID.matcher(created.getResponseBody());
        assertThat(id.find()).isTrue();
        this.secretId = id.group(1);
        assertThat(FullContext.queryString("select data from s_system.secret where id = '" + this.secretId + "'"))
                .as("sealed in the database").doesNotContain(this.value);

        EntityExchangeResult<String> read = this.client.get().uri("/api/v1/secrets/" + this.secretId).accept(SECRET)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", alice())
                .exchange().expectBody(String.class).returnResult();
        assertThat(read.getStatus().value()).isEqualTo(200);
        assertThat(read.getResponseBody()).contains(this.secretId).doesNotContain(this.value);

        EntityExchangeResult<String> data = this.client.get().uri("/api/v1/secrets/" + this.secretId + "?data").accept(MediaType.ALL)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", alice())
                .exchange().expectBody(String.class).returnResult();
        assertThat(data.getStatus().value()).isEqualTo(501);
        assertThat(String.valueOf(data.getResponseBody())).contains("feature_disabled").doesNotContain(this.value);
    }

    @Test
    @DisplayName("an Application is read without its secret, and without calling Keycloak (the harness has none: before, 400)")
    void anApplicationIsReadWithoutItsSecret() {
        for (String uri : new String[]{"/api/v1/applications/" + this.application, "/api/v1/applications"}) {
            EntityExchangeResult<String> r = this.client.get().uri(uri).accept(APPLICATION)
                    .header("X-Tenant", FullContext.TENANT_A).header("Authorization", alice())
                    .exchange().expectBody(String.class).returnResult();
            assertThat(r.getStatus().value()).as(uri + ": " + r.getResponseBody()).isEqualTo(200);
            assertThat(r.getResponseBody()).contains(this.application)
                    .doesNotContainPattern("\"remote_application_secret\"\\s*:\\s*\"");
        }
    }
}

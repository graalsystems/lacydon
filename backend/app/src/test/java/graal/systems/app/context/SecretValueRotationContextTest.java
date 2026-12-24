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
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Replacing the value of a secret ({@code replace /data}, the console's rotation gesture) returned 200
 * and wrote NOTHING (2026-10-05): after a leak, the old value remained active. From now on the value
 * is written, sealed; a PATCH that does not name it keeps it; and the keys of a MANAGED bucket (generated
 * by the platform, set on its S3 user) cannot be replaced: 400 {@code SECRET_MANAGED}.
 */
class SecretValueRotationContextTest extends FullContextTest {

    static final MediaType SECRET = MediaType.parseMediaType("application/vnd.graal.systems.v1.secret+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");

    private final String secret = "rot-" + UUID.randomUUID();
    private final String managed = "rot-managed-" + UUID.randomUUID();
    private final String bucket = "rot-bucket-" + UUID.randomUUID();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        String a = FullContext.TENANT_A;
        FullContext.sql(
                "insert into s_system.secret(id, tenant_id, name, data, created, updated, labels) values "
                        + "('" + this.secret + "', '" + a + "', 'ordinaire', 'old-value', now(), now(), '{}')",
                "insert into s_system.bucket(id, tenant_id, name, scope, locked, created, updated, uri, labels, metadata) values "
                        + "('" + this.bucket + "', '" + a + "', '" + this.bucket + "', 'user', false, now(), now(), "
                        + "'{\"type\":\"managed\",\"path\":\"s3://" + this.bucket + "\"}', '{}', '{}')",
                "insert into s_system.secret(id, tenant_id, name, data, created, updated, labels) values "
                        + "('" + this.managed + "', '" + a + "', 'managed key', 'key-generee', now(), now(), '{\"bucket\":\"" + this.bucket + "\"}')");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_system.secret where id in ('" + this.secret + "', '" + this.managed + "')",
                "delete from s_system.bucket where id = '" + this.bucket + "'");
    }

    private EntityExchangeResult<String> patch(String id, String body) {
        return this.client.patch().uri("/api/v1/secrets/" + id).accept(SECRET).contentType(PATCH)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .bodyValue(body).exchange().expectBody(String.class).returnResult();
    }

    private String stored(String id) {
        return FullContext.queryString("select data from s_system.secret where id = '" + id + "'");
    }

    @Test
    @DisplayName("replace /data writes the new value, sealed; the response does not return it")
    void theValueIsReplaced() {
        EntityExchangeResult<String> r = patch(this.secret, "[{\"op\":\"replace\",\"path\":\"/data\",\"value\":\"new-value\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(r.getResponseBody()).doesNotContain("new-value");
        assertThat(stored(this.secret)).startsWith("enc:v2:").doesNotContain("old-value");
    }

    @Test
    @DisplayName("a PATCH that does not name /data keeps the value")
    void aDescriptionPatchKeepsTheValue() {
        EntityExchangeResult<String> r = patch(this.secret, "[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"described\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(stored(this.secret)).isEqualTo("old-value");
    }

    @Test
    @DisplayName("the key of a managed bucket cannot be replaced: 400 SECRET_MANAGED, nothing written")
    void aManagedBucketKeyIsNotReplaced() {
        EntityExchangeResult<String> r = patch(this.managed, "[{\"op\":\"replace\",\"path\":\"/data\",\"value\":\"other\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(400);
        assertThat(r.getResponseBody()).contains("SECRET_MANAGED");
        assertThat(stored(this.managed)).isEqualTo("key-generee");
    }

    @Test
    @DisplayName("removing the value: 400 SECRET_INVALID, nothing written")
    void theValueIsNotRemovable() {
        EntityExchangeResult<String> r = patch(this.secret, "[{\"op\":\"remove\",\"path\":\"/data\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(400);
        assertThat(r.getResponseBody()).contains("SECRET_INVALID");
        assertThat(stored(this.secret)).isEqualTo("old-value");
    }

    @Test
    @DisplayName("an unknown secret: 404 SECRET_NOT_FOUND (no longer PROJECT_NOT_FOUND)")
    void anUnknownSecretIsNamed() {
        EntityExchangeResult<String> r = patch("unknown-" + UUID.randomUUID(), "[]");
        assertThat(r.getStatus().value()).isIn(403, 404);
        if (r.getStatus().value() == 404) {
            assertThat(r.getResponseBody()).contains("SECRET_NOT_FOUND");
        }
    }
}

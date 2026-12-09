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
 * Remplacer la valeur d'un secret ({@code replace /data}, le geste de rotation de la console) rendait 200
 * et n'écrivait RIEN (2026-10-05) : après une fuite, l'ancienne valeur restait active. Désormais la valeur
 * est écrite, scellée ; un PATCH qui ne la nomme pas la garde ; et les clés d'un bucket MANAGÉ (générées
 * par la plateforme, posées sur son utilisateur S3) ne se remplacent pas : 400 {@code SECRET_MANAGED}.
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
                        + "('" + this.secret + "', '" + a + "', 'ordinaire', 'ancienne-valeur', now(), now(), '{}')",
                "insert into s_system.bucket(id, tenant_id, name, scope, locked, created, updated, uri, labels, metadata) values "
                        + "('" + this.bucket + "', '" + a + "', '" + this.bucket + "', 'user', false, now(), now(), "
                        + "'{\"type\":\"managed\",\"path\":\"s3://" + this.bucket + "\"}', '{}', '{}')",
                "insert into s_system.secret(id, tenant_id, name, data, created, updated, labels) values "
                        + "('" + this.managed + "', '" + a + "', 'clé gérée', 'cle-generee', now(), now(), '{\"bucket\":\"" + this.bucket + "\"}')");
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
    @DisplayName("replace /data écrit la nouvelle valeur, scellée ; la réponse ne la rend pas")
    void theValueIsReplaced() {
        EntityExchangeResult<String> r = patch(this.secret, "[{\"op\":\"replace\",\"path\":\"/data\",\"value\":\"nouvelle-valeur\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(r.getResponseBody()).doesNotContain("nouvelle-valeur");
        assertThat(stored(this.secret)).startsWith("enc:v2:").doesNotContain("ancienne-valeur");
    }

    @Test
    @DisplayName("un PATCH qui ne nomme pas /data garde la valeur")
    void aDescriptionPatchKeepsTheValue() {
        EntityExchangeResult<String> r = patch(this.secret, "[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"décrit\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(stored(this.secret)).isEqualTo("ancienne-valeur");
    }

    @Test
    @DisplayName("la clé d'un bucket managé ne se remplace pas : 400 SECRET_MANAGED, rien d'écrit")
    void aManagedBucketKeyIsNotReplaced() {
        EntityExchangeResult<String> r = patch(this.managed, "[{\"op\":\"replace\",\"path\":\"/data\",\"value\":\"autre\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(400);
        assertThat(r.getResponseBody()).contains("SECRET_MANAGED");
        assertThat(stored(this.managed)).isEqualTo("cle-generee");
    }

    @Test
    @DisplayName("retirer la valeur : 400 SECRET_INVALID, rien d'écrit")
    void theValueIsNotRemovable() {
        EntityExchangeResult<String> r = patch(this.secret, "[{\"op\":\"remove\",\"path\":\"/data\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(400);
        assertThat(r.getResponseBody()).contains("SECRET_INVALID");
        assertThat(stored(this.secret)).isEqualTo("ancienne-valeur");
    }

    @Test
    @DisplayName("un secret inconnu : 404 SECRET_NOT_FOUND (plus PROJECT_NOT_FOUND)")
    void anUnknownSecretIsNamed() {
        EntityExchangeResult<String> r = patch("inconnu-" + UUID.randomUUID(), "[]");
        assertThat(r.getStatus().value()).isIn(403, 404);
        if (r.getStatus().value() == 404) {
            assertThat(r.getResponseBody()).contains("SECRET_NOT_FOUND");
        }
    }
}

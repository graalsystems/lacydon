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
 * Prod, 2026-10-30 (trace db22a7d40c623f6717e1876056d40770) : {@code POST /buckets} d'un bucket GÉRÉ sur une
 * infrastructure sans métadonnées de stockage rendait 500 ({@code getMetadata()} nul dans
 * {@code MinioManagedBucketInfrastructureAdapter}), APRÈS avoir écrit la ligne du bucket et ses deux secrets ; sans
 * {@code infrastructure_id}, « Parameter id is mandatory ». Désormais 400 nommés, rien d'écrit, et la liste des
 * buckets se lit encore quand un bucket géré vise une infrastructure incomplète.
 *
 * <p>L'infrastructure est PRIVÉE au locataire A, pas à {@code graal-admin} : le watcher des runs relit les
 * infrastructures Kubernetes du locataire plateforme, et celle-ci n'a pas de kubeconfig.</p>
 */
class ManagedBucketWithoutStorageContextTest extends FullContextTest {

    static final MediaType BUCKET = MediaType.parseMediaType("application/vnd.graal.systems.v1.bucket+json");

    private final String infrastructure = "mb-infra-" + UUID.randomUUID();
    private final String name = "mb-" + UUID.randomUUID();
    private final String orphan = "mb-orphan-" + UUID.randomUUID();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        String a = FullContext.TENANT_A;
        FullContext.sql(
                "insert into s_system.infrastructure(id, tenant_id, type, location, country, name, description, target, labels, "
                        + "created, updated, allowed_instance_types, metadata, locked) values "
                        + "('" + this.infrastructure + "', '" + a + "', 'private', 'eu-west-3', 'FR', 'sans stockage', 'mb', "
                        + "'{\"type\":\"kubernetes\",\"subtype\":\"baremetal\"}', '{}', now(), now(), '[]', null, false)",
                "insert into s_system.quota(id, tenant_id, key, level, scope, name, description, sku, \"limit\") values "
                        + "('rd-buckets', '" + a + "', 'buckets.max', 'tenant', 'tenant', 'Buckets', 'rd', null, 100000) on conflict do nothing");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_system.bucket where name in ('" + this.name + "', '" + this.orphan + "')",
                "delete from s_system.infrastructure where id = '" + this.infrastructure + "'");
    }

    private EntityExchangeResult<String> create(String uri) {
        return this.client.post().uri("/api/v1/buckets").accept(BUCKET).contentType(BUCKET)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .bodyValue("{\"name\":\"" + this.name + "\",\"uri\":" + uri + "}").exchange().expectBody(String.class).returnResult();
    }

    private String written() {
        return FullContext.queryString("select (select count(*) from s_system.bucket where name = '" + this.name + "') || '/' || "
                + "(select count(*) from s_system.secret where name like '%managed S3 bucket " + this.name + "')");
    }

    @Test
    @DisplayName("infrastructure sans métadonnées : 400 INFRASTRUCTURE_CONFIGURATION_ERROR qui nomme les clés, rien d'écrit")
    void anInfrastructureWithoutStorageIsNamed() {
        EntityExchangeResult<String> r = create("{\"type\":\"managed\",\"path\":\"s3://" + this.name + "\",\"infrastructure_id\":\"" + this.infrastructure + "\"}");

        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(400);
        assertThat(r.getResponseBody()).contains("INFRASTRUCTURE_CONFIGURATION_ERROR").contains(this.infrastructure)
                .contains("custom-blob-storage-endpoint-internal").contains("custom-blob-storage-access-id").contains("custom-blob-storage-access-secret");
        assertThat(written()).isEqualTo("0/0");
    }

    @Test
    @DisplayName("sans infrastructure_id : 400 MISSING_PARAMETER qui nomme infrastructure_id ; inconnue : INFRASTRUCTURE_NOT_FOUND")
    void theInfrastructureIdIsNamed() {
        EntityExchangeResult<String> missing = create("{\"type\":\"managed\",\"path\":\"s3://" + this.name + "\"}");
        assertThat(missing.getStatus().value()).as(missing.getResponseBody()).isEqualTo(400);
        assertThat(missing.getResponseBody()).contains("MISSING_PARAMETER").contains("infrastructure_id");

        EntityExchangeResult<String> unknown = create("{\"type\":\"managed\",\"path\":\"s3://" + this.name + "\",\"infrastructure_id\":\"mb-inconnue\"}");
        assertThat(unknown.getStatus().value()).as(unknown.getResponseBody()).isIn(400, 404);
        assertThat(unknown.getResponseBody()).contains("INFRASTRUCTURE_NOT_FOUND");
        assertThat(written()).isEqualTo("0/0");
    }

    @Test
    @DisplayName("un bucket géré sur une infrastructure incomplète ne fait plus tomber GET /buckets")
    void theListStillReads() {
        FullContext.sql("insert into s_system.bucket(id, tenant_id, name, scope, locked, created, updated, uri, labels, metadata) values "
                + "('" + this.orphan + "', '" + FullContext.TENANT_A + "', '" + this.orphan + "', 'user', false, now(), now(), "
                + "'{\"type\":\"managed\",\"path\":\"s3://" + this.orphan + "\",\"infrastructure_id\":\"" + this.infrastructure + "\"}', '{}', '{}')");

        EntityExchangeResult<String> r = this.client.get().uri("/api/v1/buckets").accept(BUCKET)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .exchange().expectBody(String.class).returnResult();

        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(r.getResponseBody()).contains(this.orphan);
    }
}

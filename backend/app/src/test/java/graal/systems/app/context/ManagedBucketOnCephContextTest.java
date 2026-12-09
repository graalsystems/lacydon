package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.scheduler.k8s.CephManagedBucketInfrastructureAdapter;
import graal.systems.system.scheduler.k8s.FakeRgw;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2026-10-30 : un bucket GÉRÉ sur une infrastructure dont le stockage est un RGW Ceph
 * ({@code custom-blob-storage-type=ceph}) rendait 400 {@code BUCKET_STORAGE_REFUSED} (#474 : le seul pilote parlait
 * l'administration MinIO). Bout en bout dans l'application entière, RGW simulé ({@link FakeRgw}) : création (utilisateur
 * RGW dédié aux clés du bucket, bucket à lui), suppression (bucket et utilisateur partent), et un RGW qui accepte
 * l'administration sans rien faire ⇒ 400 nommé, ni ligne ni secret écrits. Non vérifié contre un vrai RGW.
 */
class ManagedBucketOnCephContextTest extends FullContextTest {

    static final MediaType BUCKET = MediaType.parseMediaType("application/vnd.graal.systems.v1.bucket+json");

    private final String infrastructure = "mb-ceph-" + UUID.randomUUID();
    private final String name = "mb-ceph-" + UUID.randomUUID();
    private final FakeRgw rgw = new FakeRgw();
    private CephManagedBucketInfrastructureAdapter.RgwConnections previous;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        String a = FullContext.TENANT_A;
        FullContext.sql(
                "insert into s_system.infrastructure(id, tenant_id, type, location, country, name, description, target, labels, "
                        + "created, updated, allowed_instance_types, metadata, locked) values "
                        + "('" + this.infrastructure + "', '" + a + "', 'private', 'eu-west-3', 'FR', 'ceph', 'mb', "
                        + "'{\"type\":\"kubernetes\",\"subtype\":\"baremetal\"}', '{}', now(), now(), '[]', "
                        + "'{\"custom-blob-storage-type\":\"ceph\",\"custom-blob-storage-endpoint-internal\":\"http://rgw.test\","
                        + "\"custom-blob-storage-access-id\":\"rgw-admin\",\"custom-blob-storage-access-secret\":\"rgw-admin-secret-for-tests\"}', false)",
                "insert into s_system.quota(id, tenant_id, key, level, scope, name, description, sku, \"limit\") values "
                        + "('rd-buckets', '" + a + "', 'buckets.max', 'tenant', 'tenant', 'Buckets', 'rd', null, 100000) on conflict do nothing");
        this.previous = this.context.getBean(CephManagedBucketInfrastructureAdapter.class).setConnections(this.rgw);
    }

    @AfterEach
    void clean() {
        this.context.getBean(CephManagedBucketInfrastructureAdapter.class).setConnections(this.previous);
        FullContext.sql("delete from s_system.secret where name like '%managed S3 bucket " + this.name + "'",
                "delete from s_system.bucket where name = '" + this.name + "'",
                "delete from s_system.infrastructure where id = '" + this.infrastructure + "'");
    }

    private String bearer() {
        return "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private EntityExchangeResult<String> create() {
        return this.client.post().uri("/api/v1/buckets").accept(BUCKET).contentType(BUCKET)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", bearer())
                .bodyValue("{\"name\":\"" + this.name + "\",\"uri\":{\"type\":\"managed\",\"path\":\"s3://" + this.name
                        + "\",\"infrastructure_id\":\"" + this.infrastructure + "\"}}")
                .exchange().expectBody(String.class).returnResult();
    }

    private String written() {
        return FullContext.queryString("select (select count(*) from s_system.bucket where name = '" + this.name + "') || '/' || "
                + "(select count(*) from s_system.secret where name like '%managed S3 bucket " + this.name + "')");
    }

    @Test
    @DisplayName("création : un utilisateur RGW dédié, propriétaire du bucket ; suppression : bucket et utilisateur partent")
    void aManagedBucketLivesOnCeph() {
        EntityExchangeResult<String> created = create();

        assertThat(created.getStatus().value()).as(created.getResponseBody()).isBetween(200, 299);
        assertThat(written()).isEqualTo("1/2");
        String id = FullContext.queryString("select id from s_system.bucket where name = '" + this.name + "'");
        String uid = "mb-" + FullContext.TENANT_A + "-" + id;
        // Les clés de l'utilisateur RGW sont celles que BucketManager a scellées dans les secrets du bucket.
        assertThat(this.rgw.users).containsOnlyKeys(uid);
        assertThat(this.rgw.users.get(uid).access()).isEqualTo(FullContext.TENANT_A + "-" + id);
        assertThat(this.rgw.buckets).containsExactly(Map.entry(id, uid));
        assertThat(this.rgw.calls).contains("s3:headBucket " + id);
        assertThat(this.rgw.adminEndpoints).containsOnly("http://rgw.test as rgw-admin");
        // La réponse ne porte aucune clé en clair.
        assertThat(created.getResponseBody()).doesNotContain(this.rgw.users.get(uid).secret());

        EntityExchangeResult<String> deleted = this.client.delete().uri("/api/v1/buckets/" + id).accept(BUCKET)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", bearer())
                .exchange().expectBody(String.class).returnResult();

        assertThat(deleted.getStatus().value()).as(deleted.getResponseBody()).isBetween(200, 299);
        assertThat(this.rgw.users).isEmpty();
        assertThat(this.rgw.buckets).isEmpty();
        assertThat(written()).isEqualTo("0/0");
    }

    @Test
    @DisplayName("un RGW qui accepte l'administration sans rien faire : 400 BUCKET_STORAGE_REFUSED, ni ligne ni secret")
    void aSilentAdministrationLeavesNothing() {
        this.rgw.mode = FakeRgw.Mode.ADMIN_NOOP;

        EntityExchangeResult<String> r = create();

        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(400);
        assertThat(r.getResponseBody()).contains("BUCKET_STORAGE_REFUSED");
        assertThat(written()).isEqualTo("0/0");
        assertThat(this.rgw.users).isEmpty();
        assertThat(this.rgw.buckets).isEmpty();
    }

    @Test
    @DisplayName("custom-blob-storage-type inconnu : 400 INFRASTRUCTURE_CONFIGURATION_ERROR qui le nomme, avant toute écriture")
    void anUnknownStorageTypeIsNamedBeforeAnyWrite() {
        FullContext.sql("update s_system.infrastructure set metadata = replace(metadata, '\"ceph\"', '\"seaweedfs\"') where id = '"
                + this.infrastructure + "'");

        EntityExchangeResult<String> r = create();

        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(400);
        assertThat(r.getResponseBody()).contains("INFRASTRUCTURE_CONFIGURATION_ERROR").contains("custom-blob-storage-type").contains("seaweedfs");
        assertThat(written()).isEqualTo("0/0");
        assertThat(this.rgw.calls).isEmpty();
    }

    @Test
    @DisplayName("RGW injoignable : 503 SERVICE_UNAVAILABLE, ni ligne ni secret")
    void anOutageIs503() {
        this.rgw.mode = FakeRgw.Mode.ADMIN_DOWN;

        EntityExchangeResult<String> r = create();

        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(503);
        assertThat(written()).isEqualTo("0/0");
    }
}

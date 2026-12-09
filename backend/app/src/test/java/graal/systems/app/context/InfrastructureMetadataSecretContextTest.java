package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Infrastructure;
import graal.systems.system.ManagedBucketStorage;
import graal.systems.system.InfrastructureTenantConfiguration;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.InfrastructureTenantConfigurationRepositoryAdapter;
import graal.systems.system.storage.job.jdbc.InfrastructureMetadataSealing;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Les métadonnées secrètes d'une infrastructure (2026-10-30, ADR 0015) : {@code custom-blob-storage-access-secret},
 * le secret d'ADMINISTRATION du stockage objet des buckets gérés, était en clair en base et rendu en clair par
 * {@code GET /infrastructures/{id}} (vue Internal). Désormais scellé au démarrage (lignes d'avant), à la création
 * et au PATCH ; ouvert à la lecture pour le domaine ({@link ManagedBucketStorage#require}, ce que lit
 * {@code MinioManagedBucketInfrastructureAdapter}) ; caviardé dans toute réponse.
 */
class InfrastructureMetadataSecretContextTest extends FullContextTest {

    static final MediaType INFRA = MediaType.parseMediaType("application/vnd.graal.systems.v1.infrastructure+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");
    static final String CLEAR = "secret-admin-s3-" + UUID.randomUUID();

    private final String global = "ims-global-" + UUID.randomUUID();
    private final String owned = "ims-private-" + UUID.randomUUID();
    private String created;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        String metadata = "{\"custom-blob-storage-endpoint-internal\":\"http://minio.test:9000\","
                + "\"custom-blob-storage-access-id\":\"admin-id\",\"custom-blob-storage-access-secret\":\"" + CLEAR + "\"}";
        FullContext.sql(
                "insert into s_system.infrastructure(id, tenant_id, type, location, country, name, description, target, labels, "
                        + "created, updated, allowed_instance_types, metadata, locked) values "
                        + "('" + this.global + "', null, 'kubernetes', 'eu-west-3', 'FR', 'globale', 'ims', "
                        + "'{\"type\":\"kubernetes\",\"subtype\":\"baremetal\"}', '{}', now(), now(), '[]', '" + metadata + "', false)",
                "insert into s_system.infrastructure(id, tenant_id, type, location, country, name, description, target, labels, "
                        + "created, updated, allowed_instance_types, metadata, locked) values "
                        + "('" + this.owned + "', '" + FullContext.TENANT_A + "', 'private', 'eu-west-3', 'FR', 'privée', 'ims', "
                        + "'{\"type\":\"kubernetes\",\"subtype\":\"baremetal\"}', '{}', now(), now(), '[]', '" + metadata + "', false)");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_system.infrastructure_tenant_configuration where infrastructure_id in ('" + this.global + "', '" + this.owned + "')");
        FullContext.sql("delete from s_system.infrastructure where id in ('" + this.global + "', '" + this.owned + "'"
                + (this.created == null ? "" : ", '" + this.created + "'") + ")");
    }

    private static String stored(String id) {
        return FullContext.queryString("select metadata from s_system.infrastructure where id = '" + id + "'");
    }

    private Infrastructure opened(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(FullContext.TENANT_A);
        return this.context.getBean(InfrastructureRepositoryAdapter.class).findInfrastructureById(tenant, id).block();
    }

    private EntityExchangeResult<String> asPlatform(String method, String uri, String body) {
        var spec = this.client.method(org.springframework.http.HttpMethod.valueOf(method)).uri(uri).accept(INFRA)
                .header("X-Tenant", "graal-admin").header("Authorization", "Bearer " + FullContext.platformAdminToken());
        if (body == null) {
            return spec.exchange().expectBody(String.class).returnResult();
        }
        return spec.contentType("PATCH".equals(method) ? PATCH : INFRA).bodyValue(body).exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("au démarrage : les clés secrètes en clair sont scellées (globale et privée), s'ouvrent pour le domaine, et un second passage ne touche rien")
    void plaintextIsSealedOnceAndOpensForTheAdapter() {
        InfrastructureMetadataSealing sealing = this.context.getBean(InfrastructureMetadataSealing.class);
        // L'état, pas le compte : le scellement lancé au démarrage du contexte est asynchrone.
        sealing.sealPlaintextSecrets().block();
        for (String id : new String[]{this.global, this.owned}) {
            String sealed = stored(id);
            assertThat(sealed).as(id).doesNotContain(CLEAR).doesNotContain("\"admin-id\"").contains("enc:v2:")
                    .contains("http://minio.test:9000");
            ManagedBucketStorage storage = ManagedBucketStorage.require(opened(id));
            assertThat(storage.accessSecret()).as("ce que lit l'adaptateur des buckets gérés").isEqualTo(CLEAR);
            assertThat(storage.accessId()).isEqualTo("admin-id");
            assertThat(storage.endpoint()).isEqualTo("http://minio.test:9000");
        }
        String before = stored(this.global);
        assertThat(sealing.sealPlaintextSecrets().block()).as("rien à sceller au second passage").isZero();
        assertThat(stored(this.global)).as("idempotent").isEqualTo(before);
    }

    @Test
    @DisplayName("GET (vue Internal de la plateforme) : les valeurs secrètes sont caviardées, le reste est rendu")
    void readsAreRedacted() {
        for (String uri : new String[]{"/api/v1/infrastructures/" + this.global, "/api/v1/infrastructures"}) {
            EntityExchangeResult<String> r = asPlatform("GET", uri, null);
            assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
            assertThat(r.getResponseBody()).as(uri).doesNotContain(CLEAR).doesNotContain("enc:v")
                    .contains("\"custom-blob-storage-access-secret\":\"***\"").contains("http://minio.test:9000");
        }
    }

    @Test
    @DisplayName("PATCH : la description garde le secret scellé ; renvoyer le masque garde la valeur ; une nouvelle valeur est scellée")
    void patchesSealAndNeverWriteTheMask() {
        String uri = "/api/v1/infrastructures/" + this.global + "?skip_check=true";
        EntityExchangeResult<String> r = asPlatform("PATCH", uri, "[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"renommée\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(r.getResponseBody()).doesNotContain(CLEAR);
        assertThat(stored(this.global)).doesNotContain(CLEAR).contains("enc:v2:");
        assertThat(ManagedBucketStorage.require(opened(this.global)).accessSecret()).isEqualTo(CLEAR);

        r = asPlatform("PATCH", uri, "[{\"op\":\"replace\",\"path\":\"/metadata/custom-blob-storage-access-secret\",\"value\":\"***\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(ManagedBucketStorage.require(opened(this.global)).accessSecret()).as("le masque n'écrase pas le secret").isEqualTo(CLEAR);

        r = asPlatform("PATCH", uri, "[{\"op\":\"replace\",\"path\":\"/metadata/custom-blob-storage-access-secret\",\"value\":\"tourne\"}]");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(200);
        assertThat(r.getResponseBody()).doesNotContain("tourne");
        assertThat(stored(this.global)).doesNotContain("tourne").contains("enc:v2:");
        assertThat(ManagedBucketStorage.require(opened(this.global)).accessSecret()).isEqualTo("tourne");
    }

    @Test
    @DisplayName("POST : une métadonnée nommée comme un secret est scellée dès la création, et la réponse la caviarde")
    void creationSeals() {
        String name = "ims-cree-" + UUID.randomUUID();
        EntityExchangeResult<String> r = asPlatform("POST", "/api/v1/infrastructures?skip_check=true",
                "{\"name\":\"" + name + "\",\"description\":\"ims\",\"type\":\"kubernetes\",\"location\":\"eu-west-3\",\"country\":\"FR\","
                        + "\"target\":{\"type\":\"kubernetes\",\"subtype\":\"baremetal\"},"
                        + "\"metadata\":{\"custom-blob-storage-endpoint-internal\":\"http://minio.test:9000\","
                        + "\"custom-blob-storage-access-id\":\"admin-id\",\"custom-blob-storage-access-secret\":\"" + CLEAR + "\"}}");
        this.created = FullContext.queryString("select id from s_system.infrastructure where name = '" + name + "'");
        assertThat(r.getStatus().value()).as(r.getResponseBody()).isEqualTo(201);
        assertThat(r.getResponseBody()).doesNotContain(CLEAR);
        assertThat(this.created).isNotNull();
        assertThat(stored(this.created)).doesNotContain(CLEAR).contains("enc:v2:");
        assertThat(ManagedBucketStorage.require(opened(this.created)).accessSecret()).isEqualTo(CLEAR);
    }

    @Test
    @DisplayName("2026-10-31, s_system.infrastructure_tenant_configuration : clair d'avant scellé au démarrage (idempotent), ouvert et marqué à la lecture, scellé à la création")
    void tenantConfigurationMetadataIsSealedToo() {
        String config = "itc-" + UUID.randomUUID();
        FullContext.sql("insert into s_system.infrastructure_tenant_configuration(id, tenant_id, infrastructure_id, created, updated, metadata) values "
                + "('" + config + "', '" + FullContext.TENANT_A + "', '" + this.owned + "', now(), now(), "
                + "'{\"peering-password\":\"" + CLEAR + "\",\"vpc\":\"vpc-1\"}')");
        InfrastructureMetadataSealing sealing = this.context.getBean(InfrastructureMetadataSealing.class);
        sealing.sealPlaintextSecrets().block();
        String sealed = FullContext.queryString("select metadata from s_system.infrastructure_tenant_configuration where id = '" + config + "'");
        assertThat(sealed).doesNotContain(CLEAR).contains("enc:v2:").contains("vpc-1");
        sealing.sealPlaintextSecrets().block();
        assertThat(FullContext.queryString("select metadata from s_system.infrastructure_tenant_configuration where id = '" + config + "'"))
                .as("idempotent").isEqualTo(sealed);

        Tenant tenant = new Tenant();
        tenant.setId(FullContext.TENANT_A);
        InfrastructureTenantConfigurationRepositoryAdapter configurations = this.context.getBean(InfrastructureTenantConfigurationRepositoryAdapter.class);
        InfrastructureTenantConfiguration read = configurations.findConfigurationById(tenant, config).block();
        assertThat(read).isNotNull();
        assertThat(read.getMetadata().any().get("peering-password")).isEqualTo(CLEAR);
        assertThat(read.getMetadata().isSecret("peering-password")).isTrue();
        assertThat(read.getMetadata().isSecret("vpc")).isFalse();

        // Création : une infrastructure qui n'a pas encore de configuration pour ce locataire (contrainte unique).
        FullContext.sql("delete from s_system.infrastructure_tenant_configuration where id = '" + config + "'");
        Infrastructure infrastructure = opened(this.owned);
        InfrastructureTenantConfiguration fresh = new InfrastructureTenantConfiguration();
        graal.systems.core.Metadata metadata = new graal.systems.core.Metadata();
        metadata.set("peering-token", "jeton-" + CLEAR);
        fresh.setMetadata(metadata);
        fresh.setCreated(java.time.Instant.now());
        fresh.setUpdated(java.time.Instant.now());
        InfrastructureTenantConfiguration created = configurations.createConfiguration(tenant, infrastructure, fresh).block();
        String stored = FullContext.queryString("select metadata from s_system.infrastructure_tenant_configuration where id = '" + created.getId() + "'");
        assertThat(stored).doesNotContain(CLEAR).contains("enc:v2:");
        assertThat(configurations.findConfigurationById(tenant, created.getId()).block().getMetadata().any().get("peering-token"))
                .isEqualTo("jeton-" + CLEAR);
    }
}

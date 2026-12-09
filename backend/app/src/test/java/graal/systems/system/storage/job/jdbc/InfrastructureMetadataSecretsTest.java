package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link InfrastructureMetadataSecrets} et le JSON du scellement au démarrage, sans base (2026-10-30). */
class InfrastructureMetadataSecretsTest {

    private final TenantSecretStore store = new EncryptedMetadataTenantSecretStore("sel-de-test-de-trente-deux-caracteres");

    private static Metadata metadata() {
        Metadata metadata = new Metadata();
        metadata.set("custom-blob-storage-endpoint-internal", "http://minio:9000");
        metadata.set("custom-blob-storage-access-id", "admin");
        metadata.set("custom-blob-storage-access-secret", "s3-clair");
        metadata.set("custom-blob-storage-region", "us-east-1");
        return metadata;
    }

    @Test
    @DisplayName("à l'écriture : les clés nommées comme un secret sont scellées, le reste passe ; l'objet du domaine reste en clair, marqué")
    void forStorageSealsByName() {
        Metadata domain = metadata();
        Metadata stored = InfrastructureMetadataSecrets.forStorage(this.store, null, "inf-1", domain);

        assertThat((String) stored.any().get("custom-blob-storage-access-secret")).startsWith("enc:v2:");
        assertThat((String) stored.any().get("custom-blob-storage-access-id")).startsWith("enc:v2:");
        assertThat(stored.any().get("custom-blob-storage-endpoint-internal")).isEqualTo("http://minio:9000");
        assertThat(stored.any().get("custom-blob-storage-region")).isEqualTo("us-east-1");
        assertThat(domain.any().get("custom-blob-storage-access-secret")).isEqualTo("s3-clair");
        assertThat(domain.isSecret("custom-blob-storage-access-secret")).isTrue();
        assertThat(domain.isSecret("custom-blob-storage-region")).isFalse();

        // idempotent : une valeur déjà scellée n'est pas rescellée
        Metadata again = InfrastructureMetadataSecrets.forStorage(this.store, null, "inf-1", stored);
        assertThat(again.any().get("custom-blob-storage-access-secret")).isEqualTo(stored.any().get("custom-blob-storage-access-secret"));
    }

    @Test
    @DisplayName("à la lecture : ouvert au clair et marqué ; une infrastructure GLOBALE est scellée sous le locataire plateforme")
    void openRestoresAndMarks() {
        Metadata stored = InfrastructureMetadataSecrets.forStorage(this.store, null, "inf-1", metadata());
        Metadata opened = InfrastructureMetadataSecrets.open(this.store, "", "inf-1", stored);
        assertThat(opened.any().get("custom-blob-storage-access-secret")).isEqualTo("s3-clair");
        assertThat(opened.isSecret("custom-blob-storage-access-secret")).isTrue();
        assertThat(opened.isSecret("custom-blob-storage-endpoint-internal")).isFalse();

        Tenant platform = new Tenant();
        platform.setId(SharedConstants.ADMIN_TENANT);
        assertThat(this.store.open(platform, InfrastructureMetadataSecrets.key("inf-1", "custom-blob-storage-access-secret"),
                (String) stored.any().get("custom-blob-storage-access-secret"))).isEqualTo("s3-clair");
    }

    @Test
    @DisplayName("la donnée associée lie la valeur à SA ligne et SA clé : recopiée ailleurs, elle ne s'ouvre pas")
    void aCopiedValueDoesNotOpen() {
        Metadata stored = InfrastructureMetadataSecrets.forStorage(this.store, "t-a", "inf-1", metadata());
        Metadata elsewhere = new Metadata();
        elsewhere.set("custom-blob-storage-access-secret", stored.any().get("custom-blob-storage-access-secret"));
        assertThatThrownBy(() -> InfrastructureMetadataSecrets.open(this.store, "t-a", "inf-2", elsewhere)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> InfrastructureMetadataSecrets.open(this.store, "t-b", "inf-1", stored)).isInstanceOf(RuntimeException.class);
    }

    @Test
    @DisplayName("une ligne d'avant (en clair) se lit, caviardable ; sans coffre, rien n'est scellé")
    void legacyAndNoStore() {
        Metadata opened = InfrastructureMetadataSecrets.open(this.store, null, "inf-1", metadata());
        assertThat(opened.any().get("custom-blob-storage-access-secret")).isEqualTo("s3-clair");
        assertThat(opened.isSecret("custom-blob-storage-access-secret")).isTrue();

        Metadata clear = InfrastructureMetadataSecrets.forStorage(null, null, "inf-1", metadata());
        assertThat(clear.any().get("custom-blob-storage-access-secret")).isEqualTo("s3-clair");
        assertThat(InfrastructureMetadataSecrets.forStorage(this.store, null, "inf-1", null)).isNull();
    }

    @Test
    @DisplayName("scellement au démarrage : le JSON réécrit ne garde aucun secret en clair, et rien à faire au second passage")
    void startupSealingJson() {
        String json = "{\"custom-blob-storage-access-secret\":\"s3-clair\",\"custom-blob-storage-region\":\"us-east-1\",\"nested\":{\"a-secret\":\"x\"}}";
        String sealed = InfrastructureMetadataSealing.sealed(this.store, "default", null, json);
        assertThat(sealed).doesNotContain("s3-clair").contains("enc:v2:").contains("us-east-1");
        assertThat(InfrastructureMetadataSealing.sealed(this.store, "default", null, sealed)).isNull();
        assertThat(InfrastructureMetadataSealing.sealed(this.store, "default", null, "{\"custom-blob-storage-region\":\"x\"}")).isNull();
    }

    @Test
    @DisplayName("2026-10-31, configuration d'un locataire sur une infrastructure : scellée sous SA clé ; une valeur d'infrastructure n'y s'ouvre pas, ni l'inverse")
    void tenantConfigurationHasItsOwnKey() {
        Metadata domain = new Metadata();
        domain.set("peering-password", "p-clair");
        domain.set("vpc", "vpc-1");
        Metadata stored = InfrastructureMetadataSecrets.forStorage(this.store, "t-a", "cfg-1", domain,
                InfrastructureMetadataSecrets::tenantConfigurationKey);
        assertThat((String) stored.any().get("peering-password")).startsWith("enc:v2:");
        assertThat(stored.any().get("vpc")).isEqualTo("vpc-1");

        Metadata opened = InfrastructureMetadataSecrets.open(this.store, "t-a", "cfg-1", stored, InfrastructureMetadataSecrets::tenantConfigurationKey);
        assertThat(opened.any().get("peering-password")).isEqualTo("p-clair");
        assertThat(opened.isSecret("peering-password")).isTrue();
        assertThat(opened.isSecret("vpc")).isFalse();

        Tenant tenant = new Tenant();
        tenant.setId("t-a");
        assertThat(this.store.open(tenant, InfrastructureMetadataSecrets.tenantConfigurationKey("cfg-1", "peering-password"),
                (String) stored.any().get("peering-password"))).isEqualTo("p-clair");
        assertThatThrownBy(() -> InfrastructureMetadataSecrets.open(this.store, "t-a", "cfg-1", stored)).as("clé d'infrastructure")
                .isInstanceOf(RuntimeException.class);

        String sealed = InfrastructureMetadataSealing.sealed(this.store, "cfg-1", "t-a", "{\"peering-password\":\"p-clair\"}",
                InfrastructureMetadataSecrets::tenantConfigurationKey);
        assertThat(sealed).doesNotContain("p-clair");
        assertThat(InfrastructureMetadataSealing.sealed(this.store, "cfg-1", "t-a", sealed, InfrastructureMetadataSecrets::tenantConfigurationKey)).isNull();
    }
}

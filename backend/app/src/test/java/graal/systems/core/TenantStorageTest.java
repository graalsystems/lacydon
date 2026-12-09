package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Le garde commun aux cinq lecteurs des métadonnées de stockage (client S3, buckets, lancement d'un run, Ceph). */
class TenantStorageTest {

    @Test
    @DisplayName("clé absente, nulle ou vide : TENANT_CONFIGURATION_ERROR ; endpoint absent : null, pas « »")
    void requireAndEndpoint() {
        Metadata metadata = new Metadata();
        metadata.set("libraries-blob-storage-region", "us-east-1");
        metadata.set("libraries-blob-storage-bucket", " ");
        assertThat(TenantStorage.require(metadata, "libraries-blob-storage-region")).isEqualTo("us-east-1");
        for (String key : new String[]{"libraries-blob-storage-access-id", "libraries-blob-storage-bucket"}) {
            assertThatThrownBy(() -> TenantStorage.require(metadata, key))
                    .isInstanceOf(InternalException.class)
                    .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("TENANT_CONFIGURATION_ERROR"));
        }
        assertThatThrownBy(() -> TenantStorage.require(null, "x")).isInstanceOf(InternalException.class);
        assertThat(TenantStorage.endpoint(metadata, "libraries")).isNull();
        metadata.set("libraries-blob-storage-endpoint", "http://rgw:80");
        assertThat(TenantStorage.endpoint(metadata, "libraries")).isEqualTo("http://rgw:80");
        metadata.set("libraries-blob-storage-endpoint-internal", "http://rgw.internal:80");
        assertThat(TenantStorage.endpoint(metadata, "libraries")).as("l'interne d'abord").isEqualTo("http://rgw.internal:80");
    }

    @Test
    @DisplayName("missing : la première métadonnée qui manque (type d'abord) ; notConfigured la nomme, jamais une valeur")
    void missingAndNotConfigured() {
        Metadata metadata = new Metadata();
        assertThat(TenantStorage.missing(metadata, "datalake")).isEqualTo("datalake-blob-storage-type");
        assertThat(TenantStorage.missing(null, "datalake")).isEqualTo("datalake-blob-storage-type");
        for (String suffix : new String[]{"type", "bucket", "access-id", "access-secret"}) {
            metadata.set("datalake-blob-storage-" + suffix, "enc:v1:valeur-secrete");
        }
        assertThat(TenantStorage.missing(metadata, "datalake")).isEqualTo("datalake-blob-storage-region");
        metadata.set("datalake-blob-storage-region", "us-east-1");
        assertThat(TenantStorage.missing(metadata, "datalake")).isNull();

        InternalException refused = TenantStorage.notConfigured("datalake", "datalake-blob-storage-type");
        assertThat(refused.getError().getCode()).isEqualTo("TENANT_CONFIGURATION_ERROR");
        assertThat(refused.getMessage()).contains("object storage 'datalake'").contains("datalake-blob-storage-type")
                .doesNotContain("valeur-secrete");
    }
}

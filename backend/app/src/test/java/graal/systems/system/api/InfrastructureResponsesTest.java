package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.system.Infrastructure;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class InfrastructureResponsesTest {

    private static Infrastructure infrastructure(String secret) {
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId("inf-1");
        infrastructure.setName("cluster");
        Metadata metadata = new Metadata();
        metadata.set("custom-blob-storage-endpoint-internal", "http://minio:9000");
        metadata.set("custom-blob-storage-access-secret", secret);
        metadata.set("marquee", "x");
        metadata.markSecret("marquee");
        infrastructure.setMetadata(metadata);
        return infrastructure;
    }

    @Test
    @DisplayName("the response redacts the keys marked or named as a secret; the domain object is not touched")
    void redacts() {
        Infrastructure domain = infrastructure("s3-clair");
        Infrastructure out = InfrastructureResponses.redacted(domain);
        assertThat(out.getMetadata().any()).containsEntry("custom-blob-storage-access-secret", "***")
                .containsEntry("marquee", "***").containsEntry("custom-blob-storage-endpoint-internal", "http://minio:9000");
        assertThat(out.getName()).isEqualTo("cluster");
        assertThat(domain.getMetadata().any().get("custom-blob-storage-access-secret")).isEqualTo("s3-clair");
    }

    @Test
    @DisplayName("a PATCH that sends the mask back keeps the previous value; a real value passes")
    void keepsMaskedSecrets() {
        Infrastructure before = infrastructure("s3-clair");
        assertThat(InfrastructureResponses.keepMaskedSecrets(before, infrastructure("***")).getMetadata().any())
                .containsEntry("custom-blob-storage-access-secret", "s3-clair");
        assertThat(InfrastructureResponses.keepMaskedSecrets(before, infrastructure("new")).getMetadata().any())
                .containsEntry("custom-blob-storage-access-secret", "new");
    }
}

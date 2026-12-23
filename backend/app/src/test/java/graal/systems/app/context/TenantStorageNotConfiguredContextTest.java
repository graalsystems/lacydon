package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.web.reactive.function.BodyInserters;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A tenant WITHOUT configured object storage (the harness tenant A: empty metadata) — 2026-10-03,
 * found by graal-20 on k3d: {@code POST /libraries} returned 500 (NPE in {@code S3BlobStorageClient}).
 * Each path that reads {@code <prefix>-blob-storage-*} now returns 400 {@code TENANT_CONFIGURATION_ERROR}.
 */
class TenantStorageNotConfiguredContextTest extends FullContextTest {

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private static void assertConfigurationError(EntityExchangeResult<String> result, String what) {
        assertThat(result.getStatus().value()).as("%s: %s", what, result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).as(what).contains("TENANT_CONFIGURATION_ERROR");
    }

    @Test
    @DisplayName("POST /libraries (“libraries” storage): 400 TENANT_CONFIGURATION_ERROR, not 500")
    void libraries() {
        MultipartBodyBuilder body = new MultipartBodyBuilder();
        body.part("file", "print('ok')".getBytes()).filename("job.py").contentType(MediaType.TEXT_PLAIN);
        assertConfigurationError(this.client.post().uri("/api/v1/libraries")
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + alice())
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .accept(MediaType.parseMediaType("application/vnd.graal.systems.v1.blobmetadata+json"))
                .body(BodyInserters.fromMultipartData(body.build()))
                .exchange().expectBody(String.class).returnResult(), "library");
    }

    @Test
    @DisplayName("GET /data (storage 'datalake'): 400 TENANT_CONFIGURATION_ERROR")
    void datalake() {
        assertConfigurationError(this.client.get().uri("/api/v1/data?path=/")
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + alice())
                .accept(MediaType.parseMediaType("application/vnd.graal.systems.v1.file+json"))
                .exchange().expectBody(String.class).returnResult(), "tenant data");
    }

    @Test
    @DisplayName("POST /projects/{id}/banner (storage 'projects'): 400 TENANT_CONFIGURATION_ERROR")
    void projects() {
        MultipartBodyBuilder body = new MultipartBodyBuilder();
        body.part("file", new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF}).filename("banner.jpg").contentType(MediaType.IMAGE_JPEG);
        assertConfigurationError(this.client.post().uri("/api/v1/projects/c7-project-a/banner")
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + alice())
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(body.build()))
                .exchange().expectBody(String.class).returnResult(), "project banner");
    }
}

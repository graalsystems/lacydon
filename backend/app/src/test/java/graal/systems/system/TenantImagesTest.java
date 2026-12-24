package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Lot L1 (ADR 0083 §1, 2026-10-21): the PER-TENANT image allowlist and the registry credential. */
class TenantImagesTest {

    private static final String PUBLIC = "registry.example.com/graal-runtime/";
    private static final String CLIENT = "registry.example.com/client360/dlt:1";

    private static Tenant tenant(String allowed, String secret) {
        Tenant tenant = new Tenant();
        tenant.setId("client360");
        Metadata metadata = new Metadata();
        if (allowed != null) {
            metadata.any().put(TenantImages.KEY_ALLOWED, allowed);
        }
        if (secret != null) {
            metadata.any().put(TenantImages.KEY_REGISTRY_SECRET, secret);
        }
        tenant.setMetadata(metadata);
        return tenant;
    }

    private static Job job(String image) {
        PythonOptions options = new PythonOptions();
        options.setDockerImage(image);
        Job job = new Job();
        job.setOptions(options);
        return job;
    }

    @Test
    @DisplayName("DP-1: without a configured public project (default), no image is “public”; the tenant's list applies to all")
    void withoutPublicPrefixNothingIsPublic() {
        assertThat(TenantImages.PUBLIC_DEFAULT).isEmpty();
        assertThat(TenantImages.isPublic(PUBLIC + "python:3.11", TenantImages.PUBLIC_DEFAULT)).isFalse();
        assertThat(TenantImages.isPublic(PUBLIC + "python:3.11", "  ")).isFalse();
        assertThat(TenantImages.isPublic(PUBLIC + "python:3.11", PUBLIC)).isTrue();
        assertThatThrownBy(() -> TenantImages.check(job(PUBLIC + "python:3.11"),
                tenant("registry.example.com/client360/", null), TenantImages.PUBLIC_DEFAULT))
                .isInstanceOf(InternalException.class);
    }

    @Test
    @DisplayName("declared tenant list: an image outside the list, 400 IMAGE_NOT_ALLOWED_FOR_TENANT; the public project always passes")
    void tenantListBindsTheImage() {
        Tenant t = tenant("registry.example.com/client360/", "registry");
        TenantImages.check(job(CLIENT), t, PUBLIC);
        TenantImages.check(job(PUBLIC + "python:3.11"), t, PUBLIC);
        assertThatThrownBy(() -> TenantImages.check(job("registry.example.com/other-client/x:1"), t, PUBLIC))
                .isInstanceOfSatisfying(InternalException.class, e -> assertThat(e.getError().getCode()).isEqualTo("IMAGE_NOT_ALLOWED_FOR_TENANT"));
    }

    @Test
    @DisplayName("without a list: previous behavior (the global allowlist alone), but NO credential handed out")
    void noListMeansNoCredential() {
        Tenant t = tenant(null, "registry");
        TenantImages.check(job(CLIENT), t, PUBLIC);
        assertThat(TenantImages.needingCredentials(job(CLIENT), null, t, PUBLIC)).isEmpty();
    }

    @Test
    @DisplayName("the credential is only handed to a private image that the list authorizes; never for the public project")
    void credentialOnlyForAllowedPrivateImages() {
        Tenant t = tenant("registry.example.com/client360/", "registry");
        assertThat(TenantImages.needingCredentials(job(CLIENT), null, t, PUBLIC)).containsExactly(CLIENT);
        assertThat(TenantImages.needingCredentials(job(PUBLIC + "python:3.11"), null, t, PUBLIC)).isEmpty();
        assertThat(TenantImages.registrySecretId(t)).isEqualTo("registry");
        assertThat(TenantImages.registrySecretId(tenant(null, null))).isNull();
        assertThat(TenantImages.registryOf(CLIENT)).isEqualTo("registry.example.com");
    }
}

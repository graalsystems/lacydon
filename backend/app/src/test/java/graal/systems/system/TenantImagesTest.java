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

/** Lot L1 (ADR 0083 §1, 2026-10-21) : l'allowlist d'images PAR LOCATAIRE et l'identifiant de registre. */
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
    @DisplayName("DP-1 : sans projet public configuré (défaut), aucune image n'est « publique » ; la liste du locataire s'applique à toutes")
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
    @DisplayName("liste du tenant déclarée : une image hors liste, 400 IMAGE_NOT_ALLOWED_FOR_TENANT ; le projet public passe toujours")
    void tenantListBindsTheImage() {
        Tenant t = tenant("registry.example.com/client360/", "registre");
        TenantImages.check(job(CLIENT), t, PUBLIC);
        TenantImages.check(job(PUBLIC + "python:3.11"), t, PUBLIC);
        assertThatThrownBy(() -> TenantImages.check(job("registry.example.com/autre-client/x:1"), t, PUBLIC))
                .isInstanceOfSatisfying(InternalException.class, e -> assertThat(e.getError().getCode()).isEqualTo("IMAGE_NOT_ALLOWED_FOR_TENANT"));
    }

    @Test
    @DisplayName("sans liste : comportement d'avant (l'allowlist globale seule), mais AUCUN identifiant remis")
    void noListMeansNoCredential() {
        Tenant t = tenant(null, "registre");
        TenantImages.check(job(CLIENT), t, PUBLIC);
        assertThat(TenantImages.needingCredentials(job(CLIENT), null, t, PUBLIC)).isEmpty();
    }

    @Test
    @DisplayName("l'identifiant n'est remis qu'à une image privée que la liste autorise ; jamais pour le projet public")
    void credentialOnlyForAllowedPrivateImages() {
        Tenant t = tenant("registry.example.com/client360/", "registre");
        assertThat(TenantImages.needingCredentials(job(CLIENT), null, t, PUBLIC)).containsExactly(CLIENT);
        assertThat(TenantImages.needingCredentials(job(PUBLIC + "python:3.11"), null, t, PUBLIC)).isEmpty();
        assertThat(TenantImages.registrySecretId(t)).isEqualTo("registre");
        assertThat(TenantImages.registrySecretId(tenant(null, null))).isNull();
        assertThat(TenantImages.registryOf(CLIENT)).isEqualTo("registry.example.com");
    }
}

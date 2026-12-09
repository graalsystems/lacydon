package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.system.Job;
import graal.systems.system.PythonOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Lot L1 (ADR 0083 §1, 2026-10-21) : le secret d'image du run, lu du coffre du locataire. */
class RegistryPullSecretTest {

    private static final String IMAGE = "registry.example.com/client360/dlt:1";

    private static Secret secret(String json) {
        Secret secret = new Secret();
        secret.setData(Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8)));
        return secret;
    }

    @Test
    @DisplayName("un secret {server,username,password} du registre de l'image : accepté ; le .dockerconfigjson n'a qu'une entrée")
    void validSecretBuildsOneEntry() {
        RegistryPullSecret.Auth auth = RegistryPullSecret.authOf(
                secret("{\"server\":\"registry.example.com\",\"username\":\"robot$x\",\"password\":\"p\"}"), "reg", List.of(IMAGE));
        assertThat(RegistryPullSecret.dockerConfigJson(auth)).contains("\"registry.example.com\"").doesNotContain("docker.io");
        assertThat(RegistryPullSecret.name("abc")).isEqualTo("abc-pull");
    }

    @Test
    @DisplayName("secret d'un AUTRE registre, mal formé ou incomplet : 400 REGISTRY_SECRET_INVALID, le mot de passe n'est pas dans le message")
    void invalidSecretsAreRefused() {
        for (String json : List.of("{\"server\":\"docker.io\",\"username\":\"u\",\"password\":\"SECRET-PWD\"}",
                "pas du json SECRET-PWD", "{\"server\":\"registry.example.com\",\"username\":\"u\"}")) {
            assertThatThrownBy(() -> RegistryPullSecret.authOf(secret(json), "reg", List.of(IMAGE)))
                    .isInstanceOfSatisfying(InternalException.class, e -> assertThat(e.getError().getCode()).isEqualTo("REGISTRY_SECRET_INVALID"))
                    .hasMessageNotContaining("SECRET-PWD");
        }
    }

    private static final String PUBLIC = "registry.example.com/graal-runtime/";
    private static final String PRIVATE = "registry.example.com/graal-runtime-gpu/";
    private static final String GPU_IMAGE = PRIVATE + "pytorch-gpu:2.5";

    private static RegistryPullSecret pull(String prefix, String username, String password) {
        return new RegistryPullSecret(null, "", PUBLIC, prefix, username, password);
    }

    @Test
    @DisplayName("image de runtime sous le préfixe privé : l'identifiant de la PLATEFORME, pour le registre de l'image")
    void privateRuntimeImageGetsThePlatformCredential() {
        Optional<RegistryPullSecret.Auth> auth = pull(PRIVATE, "robot$graal-runtime-gpu-puller", "p").platformAuth(GPU_IMAGE);
        assertThat(auth).hasValueSatisfying(a -> {
            assertThat(a.server()).isEqualTo("registry.example.com");
            assertThat(a.username()).isEqualTo("robot$graal-runtime-gpu-puller");
        });
        // Le préfixe sans « / » final ne déborde pas sur un projet voisin (graal-runtime-gpu-x).
        assertThat(pull("registry.example.com/graal-runtime-gpu", "u", "p").platformAuth(PRIVATE.replace("-gpu/", "-gpu-x/") + "a:1")).isEmpty();
    }

    @Test
    @DisplayName("hors préfixe, sans préfixe, ou image nommée par le job (null) : aucun identifiant de plateforme")
    void noPlatformCredentialOutsideThePrefix() {
        assertThat(pull(PRIVATE, "u", "p").platformAuth(PUBLIC + "python:3.11")).isEmpty();
        assertThat(pull(PRIVATE, "u", "p").platformAuth(null)).isEmpty();
        assertThat(pull("", "u", "p").platformAuth(GPU_IMAGE)).isEmpty();
    }

    @Test
    @DisplayName("préfixe posé, identifiant absent : 501 runtime-image/private-pull, jamais un pull anonyme voué à l'échec")
    void prefixWithoutCredentialIs501() {
        for (RegistryPullSecret p : List.of(pull(PRIVATE, "", ""), pull(PRIVATE, "u", " "))) {
            assertThatThrownBy(() -> p.platformAuth(GPU_IMAGE))
                    .isInstanceOfSatisfying(FeatureDisabledException.class, e -> assertThat(e.getFeature()).isEqualTo(RegistryPullSecret.PRIVATE_PULL_FEATURE));
        }
    }

    @Test
    @DisplayName("resolve : un job sans image à lui, sur l'image privée, reçoit l'identifiant de plateforme sans lire le coffre du locataire")
    void resolveUsesThePlatformCredentialFirst() {
        Tenant tenant = new Tenant();
        tenant.setId("client360");
        tenant.setMetadata(new Metadata());
        Job job = new Job();
        job.setOptions(new PythonOptions());
        assertThat(pull(PRIVATE, "u", "p").resolve(tenant, job, GPU_IMAGE).block()).hasValueSatisfying(a -> assertThat(a.username()).isEqualTo("u"));
        assertThat(pull(PRIVATE, "u", "p").resolve(tenant, job, PUBLIC + "python:3.11").block()).isEmpty();
    }
}

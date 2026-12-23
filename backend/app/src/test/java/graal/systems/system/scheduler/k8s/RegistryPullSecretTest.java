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

/** Lot L1 (ADR 0083 §1, 2026-10-21): the run's image secret, read from the tenant's vault. */
class RegistryPullSecretTest {

    private static final String IMAGE = "registry.example.com/client360/dlt:1";

    private static Secret secret(String json) {
        Secret secret = new Secret();
        secret.setData(Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8)));
        return secret;
    }

    @Test
    @DisplayName("a {server,username,password} secret for the image's registry: accepted; the .dockerconfigjson has only one entry")
    void validSecretBuildsOneEntry() {
        RegistryPullSecret.Auth auth = RegistryPullSecret.authOf(
                secret("{\"server\":\"registry.example.com\",\"username\":\"robot$x\",\"password\":\"p\"}"), "reg", List.of(IMAGE));
        assertThat(RegistryPullSecret.dockerConfigJson(auth)).contains("\"registry.example.com\"").doesNotContain("docker.io");
        assertThat(RegistryPullSecret.name("abc")).isEqualTo("abc-pull");
    }

    @Test
    @DisplayName("secret for ANOTHER registry, malformed or incomplete: 400 REGISTRY_SECRET_INVALID, the password is not in the message")
    void invalidSecretsAreRefused() {
        for (String json : List.of("{\"server\":\"docker.io\",\"username\":\"u\",\"password\":\"SECRET-PWD\"}",
                "not json SECRET-PWD", "{\"server\":\"registry.example.com\",\"username\":\"u\"}")) {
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
    @DisplayName("runtime image under the private prefix: the PLATFORM's credentials, for the image's registry")
    void privateRuntimeImageGetsThePlatformCredential() {
        Optional<RegistryPullSecret.Auth> auth = pull(PRIVATE, "robot$graal-runtime-gpu-puller", "p").platformAuth(GPU_IMAGE);
        assertThat(auth).hasValueSatisfying(a -> {
            assertThat(a.server()).isEqualTo("registry.example.com");
            assertThat(a.username()).isEqualTo("robot$graal-runtime-gpu-puller");
        });
        // The prefix without a trailing "/" does not overflow onto a neighboring project (graal-runtime-gpu-x).
        assertThat(pull("registry.example.com/graal-runtime-gpu", "u", "p").platformAuth(PRIVATE.replace("-gpu/", "-gpu-x/") + "a:1")).isEmpty();
    }

    @Test
    @DisplayName("outside the prefix, without prefix, or image named by the job (null): no platform credentials")
    void noPlatformCredentialOutsideThePrefix() {
        assertThat(pull(PRIVATE, "u", "p").platformAuth(PUBLIC + "python:3.11")).isEmpty();
        assertThat(pull(PRIVATE, "u", "p").platformAuth(null)).isEmpty();
        assertThat(pull("", "u", "p").platformAuth(GPU_IMAGE)).isEmpty();
    }

    @Test
    @DisplayName("prefix set, credentials missing: 501 runtime-image/private-pull, never an anonymous pull doomed to fail")
    void prefixWithoutCredentialIs501() {
        for (RegistryPullSecret p : List.of(pull(PRIVATE, "", ""), pull(PRIVATE, "u", " "))) {
            assertThatThrownBy(() -> p.platformAuth(GPU_IMAGE))
                    .isInstanceOfSatisfying(FeatureDisabledException.class, e -> assertThat(e.getFeature()).isEqualTo(RegistryPullSecret.PRIVATE_PULL_FEATURE));
        }
    }

    @Test
    @DisplayName("resolve: a job without an image of its own, on the private image, receives the platform credentials without reading the tenant's vault")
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

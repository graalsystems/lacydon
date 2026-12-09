package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 LAYER4
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.RuntimeOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import reactor.test.StepVerifier;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Dette 53 (soldée le 2026-10-03) : la construction d'image de runtime par kaniko est RETIRÉE de
 * l'ordonnanceur. Aucun gabarit de job ordinaire ne sait plus rendre le type {@code runtime} (init
 * {@code ubuntu:xenial}, exécuteur kaniko, identifiants du registre en ligne de commande). Depuis l'ADR 0097
 * (2026-10-27), la construction a SON gabarit ({@code runtime-build.yaml.ftl}, sans root) : voir
 * {@code RuntimeBuildTemplateTest}.
 */
class RuntimeBuildRemovedTest {

    @ParameterizedTest
    @ValueSource(strings = {"job.yaml.ftl", "pod.yaml.ftl"})
    @DisplayName("Les gabarits de job n'ont plus de branche runtime ni d'image hors Harbor de ce chemin")
    void templatesHaveNoRuntimeBranch(String template) throws IOException {
        String source;
        try (InputStream in = getClass().getResourceAsStream("/templates/" + template)) {
            assertThat(in).as(template).isNotNull();
            source = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        // Le commentaire de retrait nomme kaniko et ubuntu:xenial : on ne regarde que le code.
        String code = source.replaceAll("(?s)<#--.*?-->", "");
        assertThat(code)
                .doesNotContain("kaniko")
                .doesNotContain("ubuntu:xenial")
                .doesNotContain("\"runtime\"")
                .doesNotContain("r-${key}-pvc");
    }

    @Test
    @DisplayName("ADR 0097 : un job runtime tourne TOUJOURS l'outil de la plateforme (image-builder), jamais un docker_image ; sans clé : 501")
    void resolverRunsOnlyTheImageBuilder() {
        Job job = new Job();
        job.setId("job-id");
        RuntimeOptions options = new RuntimeOptions();
        options.setDockerImage("registry.example.com/graal-runtime/toolbox:3.21");
        job.setOptions(options);

        assertThatThrownBy(() -> TestRuntimeImages.resolver().resolve(job))
                .isInstanceOfSatisfying(FeatureDisabledException.class,
                        f -> assertThat(f.getFeature()).isEqualTo("runtime-image/" + RuntimeImageResolver.IMAGE_BUILDER));
        RuntimeImageResolver configured = TestRuntimeImages.of(Map.of(RuntimeImageResolver.IMAGE_BUILDER,
                "registry.example.com/graal-runtime/image-builder:1@sha256:" + "b".repeat(64)));
        assertThat(configured.resolve(job)).isEqualTo("registry.example.com/graal-runtime/image-builder:1@sha256:" + "b".repeat(64));
    }

    @Test
    @DisplayName("L'adaptateur Kubernetes ne construit plus de runtime : 501, sans client Kubernetes")
    void adapterBuildRuntimeIs501() {
        KubernetesJobSchedulerAdapter adapter = Mockito.mock(KubernetesJobSchedulerAdapter.class,
                Mockito.CALLS_REAL_METHODS);
        StepVerifier.create(adapter.buildRuntime(null, null, new Job(), new JobRun()))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOfSatisfying(FeatureDisabledException.class,
                        f -> assertThat(f.getFeature()).isEqualTo(RuntimeOptions.BUILD_FEATURE)));
    }
}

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
 * Debt 53 (settled on 2026-10-03): runtime image building by kaniko is REMOVED from the
 * scheduler. No ordinary job template can render the {@code runtime} type anymore ({@code ubuntu:xenial}
 * init, kaniko executor, registry credentials on the command line). Since ADR 0097
 * (2026-10-27), the build has ITS own template ({@code runtime-build.yaml.ftl}, without root): see
 * {@code RuntimeBuildTemplateTest}.
 */
class RuntimeBuildRemovedTest {

    @ParameterizedTest
    @ValueSource(strings = {"job.yaml.ftl", "pod.yaml.ftl"})
    @DisplayName("Job templates no longer have a runtime branch or a non-Harbor image from that path")
    void templatesHaveNoRuntimeBranch(String template) throws IOException {
        String source;
        try (InputStream in = getClass().getResourceAsStream("/templates/" + template)) {
            assertThat(in).as(template).isNotNull();
            source = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        // The removal comment names kaniko and ubuntu:xenial: we only look at the code.
        String code = source.replaceAll("(?s)<#--.*?-->", "");
        assertThat(code)
                .doesNotContain("kaniko")
                .doesNotContain("ubuntu:xenial")
                .doesNotContain("\"runtime\"")
                .doesNotContain("r-${key}-pvc");
    }

    @Test
    @DisplayName("ADR 0097: a runtime job ALWAYS runs the platform's tool (image-builder), never a docker_image; without a key: 501")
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
    @DisplayName("The Kubernetes adapter no longer builds runtimes: 501, without a Kubernetes client")
    void adapterBuildRuntimeIs501() {
        KubernetesJobSchedulerAdapter adapter = Mockito.mock(KubernetesJobSchedulerAdapter.class,
                Mockito.CALLS_REAL_METHODS);
        StepVerifier.create(adapter.buildRuntime(null, null, new Job(), new JobRun()))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOfSatisfying(FeatureDisabledException.class,
                        f -> assertThat(f.getFeature()).isEqualTo(RuntimeOptions.BUILD_FEATURE)));
    }
}

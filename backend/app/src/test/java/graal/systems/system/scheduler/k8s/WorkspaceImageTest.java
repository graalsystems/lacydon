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
import graal.systems.system.Workspace;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A workspace image (D1, 2026-09-29): {@code vscode} and {@code jupyter} read
 * {@code graal.runtime.images.<type>}, and answer 501 when the key is empty.
 */
class WorkspaceImageTest {

    private static Workspace workspace(String type, String version) {
        Workspace workspace = new Workspace();
        workspace.setId("w1");
        workspace.setType(type);
        workspace.setVersion(version);
        return workspace;
    }

    @Test
    @DisplayName("vscode configured: the image, tag and digest of the key (ADR 0030), not the version chosen at creation")
    void vscodeReadsItsKey() {
        RuntimeImageResolver resolver = TestRuntimeImages.of(Map.of(
                "vscode", "registry.example.com/graal-runtime/code-server:4.138.0@sha256:" + "c".repeat(64)));

        String[] image = KubernetesWorkspaceSchedulerAdapter.imageAndVersion(resolver, workspace("vscode", "4.0.0-legacy"));

        assertThat(image).containsExactly("registry.example.com/graal-runtime/code-server", "4.138.0@sha256:" + "c".repeat(64));
    }

    @Test
    @DisplayName("jupyter configured: the image, tag and digest of the key; a tag ALONE is refused (ADR 0030)")
    void jupyterReadsItsKey() {
        RuntimeImageResolver resolver = TestRuntimeImages.of(Map.of(
                "jupyter", "registry.example.com/graal-runtime/jupyter:2026-09-21@sha256:" + "c".repeat(64)));

        String[] image = KubernetesWorkspaceSchedulerAdapter.imageAndVersion(resolver, workspace("jupyter", "latest"));

        assertThat(image).containsExactly("registry.example.com/graal-runtime/jupyter", "2026-09-21@sha256:" + "c".repeat(64));
        RuntimeImageResolver tagOnly = TestRuntimeImages.of(Map.of(
                "jupyter", "registry.example.com/graal-runtime/jupyter:2026-09-21"));
        assertThatThrownBy(() -> KubernetesWorkspaceSchedulerAdapter.imageAndVersion(tagOnly, workspace("jupyter", "1")))
                .isInstanceOf(FeatureDisabledException.class).hasMessageContaining("runtime-image/jupyter");
    }

    @Test
    @DisplayName("vscode without image: 501 feature_disabled runtime-image/vscode, never Docker Hub")
    void vscodeWithoutImageIsDisabled() {
        RuntimeImageResolver resolver = TestRuntimeImages.of(Map.of("vscode", ""));

        assertThatThrownBy(() -> KubernetesWorkspaceSchedulerAdapter.imageAndVersion(resolver, workspace("vscode", "1")))
                .isInstanceOf(FeatureDisabledException.class)
                .hasMessageContaining("runtime-image/vscode");
    }

    @Test
    @DisplayName("jupyter without image: 501 feature_disabled runtime-image/jupyter")
    void jupyterWithoutImageIsDisabled() {
        RuntimeImageResolver resolver = TestRuntimeImages.of(Map.of());

        assertThatThrownBy(() -> KubernetesWorkspaceSchedulerAdapter.imageAndVersion(resolver, workspace("jupyter", "1")))
                .isInstanceOf(FeatureDisabledException.class)
                .hasMessageContaining("runtime-image/jupyter");
    }

    @Test
    @DisplayName("an image with no tag or digest is refused (501 runtime-image/<type>, the log names the setting), rather than pulled as :latest")
    void anUntaggedImageIsRefused() {
        RuntimeImageResolver resolver = TestRuntimeImages.of(Map.of(
                "jupyter", "registry.example.com:443/graal-runtime/jupyter"));

        assertThatThrownBy(() -> KubernetesWorkspaceSchedulerAdapter.imageAndVersion(resolver, workspace("jupyter", "1")))
                .isInstanceOf(FeatureDisabledException.class)
                .hasMessageContaining("runtime-image/jupyter");
    }

    @Test
    @DisplayName("types not carried over (sas-studio, livecoding): 501 before any image, no more docker.io (ADR 0028)")
    void otherTypesAreFeatureDisabled() {
        // ADR 0028: the types not carried over answer 501 BEFORE any image (no more pull of docker.io/graalsystems/*).
        for (String type : new String[]{"sas-studio", "livecoding"}) {
            assertThatThrownBy(() -> KubernetesWorkspaceSchedulerAdapter.requireServable(
                    new graal.systems.core.WorkspaceKeys("workspaces-test-key"), workspace(type, "1")))
                    .isInstanceOf(FeatureDisabledException.class)
                    .hasMessageContaining("workspace/" + type);
        }
    }

    @Test
    @DisplayName("grafana, superset, metabase, zeppelin (2026-10-19): served with the workspaces key; without image, 501 runtime-image/<type>; tag alone refused")
    void theFourToolsAreServedFromTheirHarborImage() {
        graal.systems.core.WorkspaceKeys keys = new graal.systems.core.WorkspaceKeys("workspaces-test-key");
        String digest = "sha256:" + "b".repeat(64);
        for (String type : new String[]{"grafana", "superset", "metabase", "zeppelin"}) {
            KubernetesWorkspaceSchedulerAdapter.requireServable(keys, workspace(type, "1"));
            assertThatThrownBy(() -> KubernetesWorkspaceSchedulerAdapter.imageAndVersion(TestRuntimeImages.of(Map.of()), workspace(type, "1")))
                    .isInstanceOf(FeatureDisabledException.class).hasMessageContaining("runtime-image/" + type);
            RuntimeImageResolver tagOnly = TestRuntimeImages.of(Map.of(type, "registry.example.com/graal-runtime/" + type + ":abc"));
            assertThatThrownBy(() -> KubernetesWorkspaceSchedulerAdapter.imageAndVersion(tagOnly, workspace(type, "1")))
                    .isInstanceOf(FeatureDisabledException.class).hasMessageContaining("runtime-image/" + type);
            RuntimeImageResolver pinned = TestRuntimeImages.of(Map.of(type, "registry.example.com/graal-runtime/" + type + ":abc@" + digest));
            assertThat(KubernetesWorkspaceSchedulerAdapter.imageAndVersion(pinned, workspace(type, "1")))
                    .containsExactly("registry.example.com/graal-runtime/" + type, "abc@" + digest);
            assertThat(KubernetesWorkspaceSchedulerAdapter.toolPort(type)).as("port opened by the infra").isEqualTo(8080);
        }
    }
}

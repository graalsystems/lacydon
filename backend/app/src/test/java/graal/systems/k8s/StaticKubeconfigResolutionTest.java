package graal.systems.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 LAYER4
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.KubernetesTarget;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * R0.4 (review of 2026-09-28): the factory no longer RESOLVES the kubeconfig value. Before, a
 * value without the {@code base64:} prefix went through {@code resolveEmbeddedValue} then through a
 * {@code ResourceLoader}: {@code file:/etc/passwd} was read, {@code http://…} called.
 */
class StaticKubeconfigResolutionTest {

    private static final String SAFE = """
            apiVersion: v1
            kind: Config
            clusters:
              - name: k3d
                cluster: {server: "https://k3d-graal-serverlb:6443"}
            users:
              - name: graal-api
                user: {token: redacted}
            contexts:
              - name: k3d
                context: {cluster: k3d, user: graal-api}
            current-context: k3d
            """;

    private final DefaultKubernetesClientFactory factory = new DefaultKubernetesClientFactory();

    @Test
    @DisplayName("file:<path> is never read, even when the file is a valid kubeconfig")
    void aFileLocationIsNeverRead(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("kubeconfig");
        Files.writeString(file, SAFE, StandardCharsets.UTF_8);

        assertThatThrownBy(() -> this.factory.withStaticKubeconfigAsYaml(target("file:" + file)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("Kubeconfig refused");
        assertThatThrownBy(() -> this.factory.withStaticKubeconfigAsYaml(target("file:/etc/passwd")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("root:");
    }

    @Test
    @DisplayName("a kubeconfig already in the database with an exec-plugin is refused at the moment of using it")
    void anExecPluginIsRefusedAtUseTime() {
        String exec = SAFE.replace("user: {token: redacted}", "user: {exec: {command: /bin/sh, args: [-c, id]}}");
        assertThatThrownBy(() -> this.factory.withStaticKubeconfigAsYaml(target(exec)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exec");
    }

    @Test
    @DisplayName("an inline kubeconfig, in clear text or base64:, is returned as is")
    void anInlineKubeconfigIsReturnedAsIs() throws Exception {
        assertThat(this.factory.withStaticKubeconfigAsYaml(target(SAFE))).isEqualTo(SAFE);
        String b64 = "base64:" + Base64.getEncoder().encodeToString(SAFE.getBytes(StandardCharsets.UTF_8));
        assertThat(this.factory.withStaticKubeconfigAsYaml(target(b64))).isEqualTo(SAFE);
    }

    private static KubernetesTarget target(String kubeconfig) {
        KubernetesTarget target = new KubernetesTarget();
        target.setMode("kubeconfig");
        target.setKubeconfig(kubeconfig);
        return target;
    }
}

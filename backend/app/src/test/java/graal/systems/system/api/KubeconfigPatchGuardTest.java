package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.KubernetesTarget;
import graal.systems.rest.JsonUtils;
import graal.systems.system.Infrastructure;
import graal.systems.system.json.CoreJacksonConfigurer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Final check of 2026-10-24, item 2: the JSON Patch of an infrastructure never reads, tests, copies
 * or moves its kubeconfig; it can only replace it.
 */
class KubeconfigPatchGuardTest {

    private static final String SECRET = "apiVersion: v1\nusers: [{name: u, user: {token: token-secret}}]\n";

    private static ObjectMapper mapper() {
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        return builder.build();
    }

    private static Infrastructure infrastructure() {
        KubernetesTarget target = new KubernetesTarget();
        target.setKubeconfig(SECRET);
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId("inf-1");
        infrastructure.setName("cluster");
        infrastructure.setDescription("before");
        infrastructure.setTarget(target);
        return infrastructure;
    }

    private static JsonNode patch(String json) {
        return mapper().readTree(json);
    }

    @Test
    @DisplayName("copy, move, test, remove, path under the kubeconfig, read of an ancestor (root, /target): 400 KUBECONFIG_PATCH_REFUSED")
    void readingOperationsAreRefused() {
        for (String operation : List.of(
                "[{\"op\":\"copy\",\"from\":\"/target/kubeconfig\",\"path\":\"/description\"}]",
                "[{\"op\":\"move\",\"from\":\"/target/kubeconfig\",\"path\":\"/description\"}]",
                "[{\"op\":\"copy\",\"from\":\"/target\",\"path\":\"/metadata/leak\"}]",
                "[{\"op\":\"copy\",\"from\":\"\",\"path\":\"/metadata/leak\"}]",
                "[{\"op\":\"test\",\"path\":\"/target/kubeconfig\",\"value\":\"guessed\"}]",
                "[{\"op\":\"test\",\"path\":\"/target\",\"value\":{}}]",
                "[{\"op\":\"remove\",\"path\":\"/target/kubeconfig\"}]",
                "[{\"op\":\"replace\",\"path\":\"/target/kubeconfig/0\",\"value\":\"x\"}]")) {
            assertThatThrownBy(() -> KubeconfigPatchGuard.check(patch(operation)))
                    .as(operation)
                    .isInstanceOfSatisfying(InternalException.class, e -> {
                        assertThat(e.getError().getCode()).isEqualTo("KUBECONFIG_PATCH_REFUSED");
                        assertThat(e.getError().getMessage()).doesNotContain("token-secret");
                    });
        }
    }

    @Test
    @DisplayName("direct add or replace of the kubeconfig, and the rest of the entity: accepted")
    void writingTheKubeconfigIsAccepted() {
        KubeconfigPatchGuard.check(patch("[{\"op\":\"replace\",\"path\":\"/target/kubeconfig\",\"value\":\"new\"}]"));
        KubeconfigPatchGuard.check(patch("[{\"op\":\"add\",\"path\":\"/target/kubeconfig\",\"value\":\"new\"}]"));
        KubeconfigPatchGuard.check(patch("[{\"op\":\"replace\",\"path\":\"/target/namespace\",\"value\":\"team\"},{\"op\":\"copy\",\"from\":\"/name\",\"path\":\"/description\"}]"));
    }

    @Test
    @DisplayName("apply: kubeconfig masked during the patch, put back if not replaced, replaced if it is; the entity read is intact")
    void theKubeconfigIsMaskedWhilePatching() {
        ObjectMapper mapper = mapper();
        Infrastructure read = infrastructure();

        Infrastructure described = KubeconfigPatchGuard.apply(mapper, JsonUtils.toJsonPatch(
                patch("[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"after\"}]")), read);
        assertThat(described.getDescription()).isEqualTo("after");
        assertThat(((KubernetesTarget) described.getTarget()).getKubeconfig()).isEqualTo(SECRET);

        Infrastructure replaced = KubeconfigPatchGuard.apply(mapper, JsonUtils.toJsonPatch(
                patch("[{\"op\":\"replace\",\"path\":\"/target/kubeconfig\",\"value\":\"new\"}]")), read);
        assertThat(((KubernetesTarget) replaced.getTarget()).getKubeconfig()).isEqualTo("new");

        // Without the check guard: copying the target is refused by the patch itself (JsonUtils, value outside
        // the public view, 2026-10-25), even before the second barrier of the mask — and nothing leaks in the message.
        assertThatThrownBy(() -> KubeconfigPatchGuard.apply(mapper, JsonUtils.toJsonPatch(
                patch("[{\"op\":\"copy\",\"from\":\"/target/kubeconfig\",\"path\":\"/description\"}]")), read))
                .isInstanceOf(com.github.fge.jsonpatch.JsonPatchException.class)
                .hasMessageNotContaining(SECRET);
        assertThat(((KubernetesTarget) read.getTarget()).getKubeconfig()).as("the infrastructure read is not modified").isEqualTo(SECRET);
    }
}

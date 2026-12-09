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
 * Vérification finale du 2026-10-24, point 2 : le JSON Patch d'une infrastructure ne lit, ne teste, ne copie
 * ni ne déplace jamais son kubeconfig ; il ne peut que le remplacer.
 */
class KubeconfigPatchGuardTest {

    private static final String SECRET = "apiVersion: v1\nusers: [{name: u, user: {token: jeton-secret}}]\n";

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
        infrastructure.setDescription("avant");
        infrastructure.setTarget(target);
        return infrastructure;
    }

    private static JsonNode patch(String json) {
        return mapper().readTree(json);
    }

    @Test
    @DisplayName("copy, move, test, remove, chemin sous le kubeconfig, lecture d'un ancêtre (racine, /target) : 400 KUBECONFIG_PATCH_REFUSED")
    void readingOperationsAreRefused() {
        for (String operation : List.of(
                "[{\"op\":\"copy\",\"from\":\"/target/kubeconfig\",\"path\":\"/description\"}]",
                "[{\"op\":\"move\",\"from\":\"/target/kubeconfig\",\"path\":\"/description\"}]",
                "[{\"op\":\"copy\",\"from\":\"/target\",\"path\":\"/metadata/fuite\"}]",
                "[{\"op\":\"copy\",\"from\":\"\",\"path\":\"/metadata/fuite\"}]",
                "[{\"op\":\"test\",\"path\":\"/target/kubeconfig\",\"value\":\"devine\"}]",
                "[{\"op\":\"test\",\"path\":\"/target\",\"value\":{}}]",
                "[{\"op\":\"remove\",\"path\":\"/target/kubeconfig\"}]",
                "[{\"op\":\"replace\",\"path\":\"/target/kubeconfig/0\",\"value\":\"x\"}]")) {
            assertThatThrownBy(() -> KubeconfigPatchGuard.check(patch(operation)))
                    .as(operation)
                    .isInstanceOfSatisfying(InternalException.class, e -> {
                        assertThat(e.getError().getCode()).isEqualTo("KUBECONFIG_PATCH_REFUSED");
                        assertThat(e.getError().getMessage()).doesNotContain("jeton-secret");
                    });
        }
    }

    @Test
    @DisplayName("add ou replace direct du kubeconfig, et le reste de l'entité : acceptés")
    void writingTheKubeconfigIsAccepted() {
        KubeconfigPatchGuard.check(patch("[{\"op\":\"replace\",\"path\":\"/target/kubeconfig\",\"value\":\"nouveau\"}]"));
        KubeconfigPatchGuard.check(patch("[{\"op\":\"add\",\"path\":\"/target/kubeconfig\",\"value\":\"nouveau\"}]"));
        KubeconfigPatchGuard.check(patch("[{\"op\":\"replace\",\"path\":\"/target/namespace\",\"value\":\"equipe\"},{\"op\":\"copy\",\"from\":\"/name\",\"path\":\"/description\"}]"));
    }

    @Test
    @DisplayName("apply : kubeconfig masqué pendant le patch, remis s'il n'est pas remplacé, remplacé s'il l'est ; l'entité lue est intacte")
    void theKubeconfigIsMaskedWhilePatching() {
        ObjectMapper mapper = mapper();
        Infrastructure read = infrastructure();

        Infrastructure described = KubeconfigPatchGuard.apply(mapper, JsonUtils.toJsonPatch(
                patch("[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"apres\"}]")), read);
        assertThat(described.getDescription()).isEqualTo("apres");
        assertThat(((KubernetesTarget) described.getTarget()).getKubeconfig()).isEqualTo(SECRET);

        Infrastructure replaced = KubeconfigPatchGuard.apply(mapper, JsonUtils.toJsonPatch(
                patch("[{\"op\":\"replace\",\"path\":\"/target/kubeconfig\",\"value\":\"nouveau\"}]")), read);
        assertThat(((KubernetesTarget) replaced.getTarget()).getKubeconfig()).isEqualTo("nouveau");

        // Sans la garde de check : la copie de la cible est refusée par le patch lui-même (JsonUtils, valeur hors de
        // la vue publique, 2026-10-25), avant même la seconde barrière du masque — et rien ne fuit dans le message.
        assertThatThrownBy(() -> KubeconfigPatchGuard.apply(mapper, JsonUtils.toJsonPatch(
                patch("[{\"op\":\"copy\",\"from\":\"/target/kubeconfig\",\"path\":\"/description\"}]")), read))
                .isInstanceOf(com.github.fge.jsonpatch.JsonPatchException.class)
                .hasMessageNotContaining(SECRET);
        assertThat(((KubernetesTarget) read.getTarget()).getKubeconfig()).as("l'infrastructure lue n'est pas modifiée").isEqualTo(SECRET);
    }
}

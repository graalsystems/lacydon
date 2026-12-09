package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.github.fge.jsonpatch.JsonPatch;
import graal.systems.core.KubernetesTarget;
import graal.systems.rest.JsonUtils;
import graal.systems.system.Infrastructure;
import graal.systems.system.StandardErrorCodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

/**
 * Le JSON Patch d'une infrastructure ne LIT jamais son kubeconfig (vérification finale du 2026-10-24, point 2).
 *
 * <p>Le patch s'applique à l'entité entière, kubeconfig descellé compris : {@code copy} de
 * {@code /target/kubeconfig} (ou de {@code /target}, ou de la racine) vers {@code /description} l'aurait
 * rendu dans la vue publique, {@code test} en aurait fait un oracle, {@code move} l'aurait déplacé.</p>
 * <ol>
 *   <li>{@link #check} : 400 {@code KUBECONFIG_PATCH_REFUSED} pour toute opération dont {@code from} lit le
 *       kubeconfig ou un de ses ancêtres, tout {@code test} qui le couvre, tout chemin SOUS lui, et tout
 *       autre verbe que {@code add} / {@code replace} sur {@code /target/kubeconfig} lui-même ;</li>
 *   <li>{@link #apply} : le patch s'applique à une copie dont le kubeconfig est MASQUÉ (valeur aléatoire) ;
 *       la valeur d'origine est remise si le patch ne l'a pas remplacée, et le masque retrouvé ailleurs dans
 *       le résultat est un refus.</li>
 * </ol>
 */
final class KubeconfigPatchGuard {

    static final String POINTER = "/target/kubeconfig";

    private KubeconfigPatchGuard() {
    }

    /** Refuse les opérations qui lisent, testent ou visent sous le kubeconfig. */
    static JsonNode check(JsonNode patch) {
        if (patch == null || !patch.isArray()) {
            return patch;
        }
        for (JsonNode operation : patch) {
            String op = operation.path("op").asString("");
            String path = operation.hasNonNull("path") ? operation.get("path").asString() : null;
            String from = operation.hasNonNull("from") ? operation.get("from").asString() : null;
            if (from != null && covers(from)) {
                throw refused(op, from);
            }
            if ("test".equals(op) && path != null && covers(path)) {
                throw refused(op, path);
            }
            if (path != null && path.startsWith(POINTER + "/")) {
                throw refused(op, path);
            }
            if (POINTER.equals(path) && !"add".equals(op) && !"replace".equals(op)) {
                throw refused(op, path);
            }
        }
        return patch;
    }

    /** Le pointeur désigne-t-il le kubeconfig, un de ses descendants ou un de ses ancêtres (racine, {@code /target}) ? */
    static boolean covers(String pointer) {
        return pointer.isEmpty() || pointer.equals(POINTER) || pointer.startsWith(POINTER + "/") || POINTER.startsWith(pointer + "/");
    }

    private static RuntimeException refused(String op, String pointer) {
        return StandardErrorCodes.KUBECONFIG_PATCH_REFUSED.wrapAsException(op.isEmpty() ? "?" : op, pointer.isEmpty() ? "/" : pointer);
    }

    /**
     * Applique le patch au kubeconfig masqué, sans toucher à {@code entity} (l'infrastructure lue, comparée
     * ensuite à la patchée par le gestionnaire).
     */
    static Infrastructure apply(ObjectMapper objectMapper, JsonPatch patch, Infrastructure entity) {
        KubernetesTarget target = entity.getTarget() instanceof KubernetesTarget k ? k : null;
        String original = target == null ? null : target.getKubeconfig();
        if (original == null) {
            return JsonUtils.applyPatch(objectMapper, patch, entity, Infrastructure.class);
        }
        String mask = "masked-kubeconfig-" + UUID.randomUUID();
        Infrastructure patched;
        try {
            target.setKubeconfig(mask);
            patched = JsonUtils.applyPatch(objectMapper, patch, entity, Infrastructure.class);
        } finally {
            target.setKubeconfig(original);
        }
        if (patched.getTarget() instanceof KubernetesTarget after && mask.equals(after.getKubeconfig())) {
            after.setKubeconfig(original);
        }
        // Seconde barrière : le masque n'apparaît nulle part ailleurs (un chemin d'accès que check n'a pas prévu).
        if (objectMapper.writeValueAsString(patched).contains(mask)) {
            throw refused("copy", POINTER);
        }
        return patched;
    }
}

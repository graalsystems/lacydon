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
 * The JSON Patch of an infrastructure never READS its kubeconfig (final check of 2026-10-24, item 2).
 *
 * <p>The patch applies to the whole entity, unsealed kubeconfig included: {@code copy} of
 * {@code /target/kubeconfig} (or of {@code /target}, or of the root) to {@code /description} would have
 * returned it in the public view, {@code test} would have made it an oracle, {@code move} would have moved
 * it.</p>
 * <ol>
 *   <li>{@link #check}: 400 {@code KUBECONFIG_PATCH_REFUSED} for any operation whose {@code from} reads the
 *       kubeconfig or one of its ancestors, any {@code test} that covers it, any path UNDER it, and any
 *       verb other than {@code add} / {@code replace} on {@code /target/kubeconfig} itself;</li>
 *   <li>{@link #apply}: the patch applies to a copy whose kubeconfig is MASKED (random value);
 *       the original value is put back if the patch did not replace it, and finding the mask elsewhere in
 *       the result is a refusal.</li>
 * </ol>
 */
final class KubeconfigPatchGuard {

    static final String POINTER = "/target/kubeconfig";

    private KubeconfigPatchGuard() {
    }

    /** Refuses the operations that read, test or target under the kubeconfig. */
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

    /**
     * Does the pointer designate the kubeconfig, one of its descendants or one of its ancestors (root,
     * {@code /target})?
     */
    static boolean covers(String pointer) {
        return pointer.isEmpty() || pointer.equals(POINTER) || pointer.startsWith(POINTER + "/") || POINTER.startsWith(pointer + "/");
    }

    private static RuntimeException refused(String op, String pointer) {
        return StandardErrorCodes.KUBECONFIG_PATCH_REFUSED.wrapAsException(op.isEmpty() ? "?" : op, pointer.isEmpty() ? "/" : pointer);
    }

    /**
     * Applies the patch to the masked kubeconfig, without touching {@code entity} (the read infrastructure,
     * then compared with the patched one by the manager).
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
        // Second barrier: the mask appears nowhere else (an access path that check did not foresee).
        if (objectMapper.writeValueAsString(patched).contains(mask)) {
            throw refused("copy", POINTER);
        }
        return patched;
    }
}

package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Où un pod GPU peut tourner sur une infrastructure (ou un device) : lu dans SES métadonnées, jamais
 * deviné (F4.3, lot L05 ; remplace l'affinité {@code gpu=yes} codée en dur du legacy).
 *
 * <pre>
 * metadata.gpu = {
 *   "enabled": true,                                   // obligatoire : sans lui, aucun run GPU
 *   "resource": "nvidia.com/gpu",                      // la ressource étendue demandée (défaut)
 *   "node_selector": {"nvidia.com/gpu.present": "true"},
 *   "tolerations": [{"key": "nvidia.com/gpu", "operator": "Exists", "effect": "NoSchedule"}]
 * }
 * </pre>
 *
 * <p>Sans {@code tolerations}, celle du plugin NVIDIA ({@code nvidia.com/gpu}, {@code Exists},
 * {@code NoSchedule}) est posée. Une infrastructure qui ne déclare pas {@code enabled: true} n'a
 * <strong>aucun nœud GPU connu</strong> : un run GPU y est refusé en 400 {@code GPU_UNAVAILABLE},
 * avant tout objet Kubernetes — le Role de graal-api ne lit pas les nœuds (objets cluster-scoped), et
 * un pod qui attendrait une carte absente resterait {@code Pending} jusqu'à son délai.</p>
 *
 * @param resource     le nom de la ressource étendue ({@code nvidia.com/gpu})
 * @param nodeSelector les labels de nœud exigés
 * @param tolerations  les tolérances posées sur le pod
 */
public record GpuScheduling(String resource, Map<String, String> nodeSelector, List<Map<String, String>> tolerations) {

    public static final String METADATA_KEY = "gpu";
    public static final String DEFAULT_RESOURCE = "nvidia.com/gpu";

    private static final Pattern RESOURCE = Pattern.compile("[a-z0-9]([-a-z0-9.]*[a-z0-9])?/[a-z0-9]([-a-z0-9.]*[a-z0-9])?");
    private static final Pattern LABEL_KEY = Pattern.compile("([a-z0-9]([-a-z0-9.]*[a-z0-9])?/)?[A-Za-z0-9]([-A-Za-z0-9_.]*[A-Za-z0-9])?");
    private static final Pattern LABEL_VALUE = Pattern.compile("([A-Za-z0-9]([-A-Za-z0-9_.]*[A-Za-z0-9])?)?");
    private static final Set<String> OPERATORS = Set.of("Exists", "Equal");
    private static final Set<String> EFFECTS = Set.of("NoSchedule", "PreferNoSchedule", "NoExecute");

    /** Le placement GPU déclaré par la cible ; vide si elle n'en déclare pas (ou pas {@code enabled}). */
    public static Optional<GpuScheduling> of(WithTargetAndMetadata target) {
        Metadata metadata = target == null ? null : target.getMetadata();
        Object raw = metadata == null ? null : metadata.any().get(METADATA_KEY);
        if (!(raw instanceof Map<?, ?> gpu) || !Boolean.TRUE.equals(asBoolean(gpu.get("enabled")))) {
            return Optional.empty();
        }
        String resource = gpu.get("resource") == null ? DEFAULT_RESOURCE : String.valueOf(gpu.get("resource")).trim();
        if (!RESOURCE.matcher(resource).matches() || resource.length() > 253) {
            throw new IllegalArgumentException("metadata.gpu.resource is not a resource name: " + resource);
        }
        Map<String, String> selector = new LinkedHashMap<>();
        if (gpu.get("node_selector") instanceof Map<?, ?> labels) {
            labels.forEach((k, v) -> {
                String key = String.valueOf(k);
                String value = v == null ? "" : String.valueOf(v);
                if (!LABEL_KEY.matcher(key).matches() || key.length() > 316 || !LABEL_VALUE.matcher(value).matches() || value.length() > 63) {
                    throw new IllegalArgumentException("metadata.gpu.node_selector has an invalid label: " + key);
                }
                selector.put(key, value);
            });
        }
        List<Map<String, String>> tolerations = new ArrayList<>();
        if (gpu.get("tolerations") instanceof List<?> list) {
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> t)) {
                    throw new IllegalArgumentException("metadata.gpu.tolerations must be a list of objects");
                }
                tolerations.add(toleration(t));
            }
        } else {
            tolerations.add(Map.of("key", DEFAULT_RESOURCE, "operator", "Exists", "effect", "NoSchedule"));
        }
        return Optional.of(new GpuScheduling(resource, Map.copyOf(selector), List.copyOf(tolerations)));
    }

    private static Map<String, String> toleration(Map<?, ?> t) {
        String key = t.get("key") == null ? "" : String.valueOf(t.get("key"));
        String operator = t.get("operator") == null ? "Exists" : String.valueOf(t.get("operator"));
        String effect = t.get("effect") == null ? "NoSchedule" : String.valueOf(t.get("effect"));
        String value = t.get("value") == null ? "" : String.valueOf(t.get("value"));
        if (!OPERATORS.contains(operator) || !EFFECTS.contains(effect)
                || (!key.isEmpty() && !LABEL_KEY.matcher(key).matches()) || !LABEL_VALUE.matcher(value).matches()
                || ("Exists".equals(operator) && !value.isEmpty())) {
            throw new IllegalArgumentException("metadata.gpu.tolerations has an invalid toleration: " + key);
        }
        Map<String, String> toleration = new LinkedHashMap<>();
        if (!key.isEmpty()) {
            toleration.put("key", key);
        }
        toleration.put("operator", operator);
        if (!value.isEmpty()) {
            toleration.put("value", value);
        }
        toleration.put("effect", effect);
        return Map.copyOf(toleration);
    }

    private static Boolean asBoolean(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        return value != null && StringUtils.equalsIgnoreCase(String.valueOf(value), "true");
    }

    /** Les types de job qui savent se servir d'une carte (images {@code <type>-gpu}). */
    public static boolean supportsGpu(Options options) {
        return options instanceof TensorflowOptions || options instanceof PytorchOptions || options instanceof XgboostOptions;
    }

    /**
     * Le type d'instance du POD d'un job (celui des membres pour un entraînement distribué), après le
     * choix éventuel du lancement — celui qui doit porter les cartes.
     */
    public static String podInstanceType(Options options) {
        return DistributedTraining.of(options).map(DistributedTraining::instanceType)
                .filter(StringUtils::isNotBlank)
                .orElse(options.getInstanceType());
    }
}

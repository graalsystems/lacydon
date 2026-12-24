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
 * Where a GPU pod can run on an infrastructure (or a device): read from ITS metadata, never
 * guessed (F4.3, lot L05; replaces the legacy's hardcoded {@code gpu=yes} affinity).
 *
 * <pre>
 * metadata.gpu = {
 *   "enabled": true,                                   // mandatory: without it, no GPU run
 *   "resource": "nvidia.com/gpu",                      // the requested extended resource (default)
 *   "node_selector": {"nvidia.com/gpu.present": "true"},
 *   "tolerations": [{"key": "nvidia.com/gpu", "operator": "Exists", "effect": "NoSchedule"}]
 * }
 * </pre>
 *
 * <p>Without {@code tolerations}, that of the NVIDIA plugin ({@code nvidia.com/gpu}, {@code Exists},
 * {@code NoSchedule}) is set. An infrastructure that does not declare {@code enabled: true} has
 * <strong>no known GPU node</strong>: a GPU run is refused there with 400 {@code GPU_UNAVAILABLE},
 * before any Kubernetes object — graal-api's Role does not read nodes (cluster-scoped objects), and
 * a pod waiting for an absent card would stay {@code Pending} until its deadline.</p>
 *
 * @param resource     the name of the extended resource ({@code nvidia.com/gpu})
 * @param nodeSelector the required node labels
 * @param tolerations  the tolerations set on the pod
 */
public record GpuScheduling(String resource, Map<String, String> nodeSelector, List<Map<String, String>> tolerations) {

    public static final String METADATA_KEY = "gpu";
    public static final String DEFAULT_RESOURCE = "nvidia.com/gpu";

    private static final Pattern RESOURCE = Pattern.compile("[a-z0-9]([-a-z0-9.]*[a-z0-9])?/[a-z0-9]([-a-z0-9.]*[a-z0-9])?");
    private static final Pattern LABEL_KEY = Pattern.compile("([a-z0-9]([-a-z0-9.]*[a-z0-9])?/)?[A-Za-z0-9]([-A-Za-z0-9_.]*[A-Za-z0-9])?");
    private static final Pattern LABEL_VALUE = Pattern.compile("([A-Za-z0-9]([-A-Za-z0-9_.]*[A-Za-z0-9])?)?");
    private static final Set<String> OPERATORS = Set.of("Exists", "Equal");
    private static final Set<String> EFFECTS = Set.of("NoSchedule", "PreferNoSchedule", "NoExecute");

    /** The GPU placement declared by the target; empty if it declares none (or no {@code enabled}). */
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

    /** The job types that know how to use a card ({@code <type>-gpu} images). */
    public static boolean supportsGpu(Options options) {
        return options instanceof TensorflowOptions || options instanceof PytorchOptions || options instanceof XgboostOptions;
    }

    /**
     * The instance type of the POD of a job (that of the members for a distributed training), after the
     * possible launch-time choice — the one that must carry the cards.
     */
    public static String podInstanceType(Options options) {
        return DistributedTraining.of(options).map(DistributedTraining::instanceType)
                .filter(StringUtils::isNotBlank)
                .orElse(options.getInstanceType());
    }
}

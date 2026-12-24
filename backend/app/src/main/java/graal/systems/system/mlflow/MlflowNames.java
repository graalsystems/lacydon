package graal.systems.system.mlflow;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The naming and ownership conventions SHARED with the {@code system.api.mlflow} proxy
 * (copied, not imported: two adapters do not depend on each other,
 * {@code HexagonalArchitectureTest}). Changing them on one side without the other would break cross
 * visibility: what the {@code mlflow} client writes through the proxy would no longer be visible in {@code
 * /api/v1}.
 * {@code MlflowNamesAgreementTest} compares the two.
 */
public final class MlflowNames {

    public static final String TAG_TENANT = "graal.tenant";
    public static final String TAG_PROJECT = "graal.project";
    public static final String RESERVED_TAG_PREFIX = "graal.";

    private MlflowNames() {
    }

    /** Prefix of an experiment: {@code <tenant>/<project>/}. */
    public static String experimentPrefix(String tenant, String project) {
        return tenant + "/" + project + "/";
    }

    /** Prefix of a registered model: {@code <tenant>.<project>.} (MLflow refuses "/" and ":"). */
    public static String registryPrefix(String tenant, String project) {
        return tenant + "." + project + ".";
    }

    public static String registered(String tenant, String project, String name) {
        return registryPrefix(tenant, project) + name;
    }

    /** The graal identifier of a model: {@code <project>.<name>} — the project identifier contains no dot. */
    public static String modelId(String project, String name) {
        return project + "." + name;
    }

    public static String quote(String value) {
        return value.replace("'", "''");
    }

    /**
     * A value of MLflow's filter language, between single quotes and escaped ({@code '} doubled):
     * the filter is not SQL, but MLflow translates it into SQL; a value must never break out of it.
     */
    public static String literal(String value) {
        return "'" + quote(value) + "'";
    }

    /** {@code tags.`<key>` = '<value>'}. */
    public static String tagEquals(String key, String value) {
        return "tags.`" + key + "` = " + literal(value);
    }

    public static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : value.asString();
    }

    public static String tag(JsonNode node, String key) {
        JsonNode tags = node == null ? null : node.get("tags");
        if (tags != null && tags.isArray()) {
            for (JsonNode tag : tags) {
                if (key.equals(text(tag, "key"))) {
                    return text(tag, "value");
                }
            }
        } else if (tags != null && tags.isObject()) {
            JsonNode value = tags.get(key);
            return value == null || value.isNull() ? null : value.asString();
        }
        return null;
    }

    /** The tags other than {@code graal.*} (and other than {@code mlflow.*}, reserved for MLflow). */
    public static Map<String, String> userTags(JsonNode node) {
        Map<String, String> tags = new LinkedHashMap<>();
        JsonNode array = node == null ? null : node.get("tags");
        if (array != null && array.isArray()) {
            for (JsonNode tag : array) {
                String key = text(tag, "key");
                if (key != null && !key.startsWith(RESERVED_TAG_PREFIX) && !key.startsWith("mlflow.")) {
                    tags.put(key, text(tag, "value"));
                }
            }
        }
        return tags;
    }

    /** A safe file name for a version's archive. */
    public static String fileName(String name) {
        String safe = name == null ? "model" : name.replaceAll("[^A-Za-z0-9._-]", "_");
        return safe.isBlank() ? "model" : safe;
    }
}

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
 * Les conventions de nommage et d'appartenance PARTAGÉES avec le proxy {@code system.api.mlflow}
 * (recopiées, pas importées : deux adaptateurs ne dépendent pas l'un de l'autre,
 * {@code HexagonalArchitectureTest}). Les changer d'un côté sans l'autre casserait la visibilité
 * croisée : ce que le client {@code mlflow} écrit par le proxy ne se verrait plus dans {@code /api/v1}.
 * {@code MlflowNamesAgreementTest} compare les deux.
 */
public final class MlflowNames {

    public static final String TAG_TENANT = "graal.tenant";
    public static final String TAG_PROJECT = "graal.project";
    public static final String RESERVED_TAG_PREFIX = "graal.";

    private MlflowNames() {
    }

    /** Préfixe d'une expérience : {@code <locataire>/<projet>/}. */
    public static String experimentPrefix(String tenant, String project) {
        return tenant + "/" + project + "/";
    }

    /** Préfixe d'un modèle enregistré : {@code <locataire>.<projet>.} (MLflow refuse « / » et « : »). */
    public static String registryPrefix(String tenant, String project) {
        return tenant + "." + project + ".";
    }

    public static String registered(String tenant, String project, String name) {
        return registryPrefix(tenant, project) + name;
    }

    /** L'identifiant graal d'un modèle : {@code <projet>.<nom>} — l'identifiant de projet ne porte pas de point. */
    public static String modelId(String project, String name) {
        return project + "." + name;
    }

    public static String quote(String value) {
        return value.replace("'", "''");
    }

    /**
     * Une valeur du langage de filtre de MLflow, entre apostrophes et échappée ({@code '} doublée) :
     * le filtre n'est pas du SQL, mais MLflow le traduit en SQL ; une valeur ne doit jamais en sortir.
     */
    public static String literal(String value) {
        return "'" + quote(value) + "'";
    }

    /** {@code tags.`<clé>` = '<valeur>'}. */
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

    /** Les tags hors {@code graal.*} (et hors {@code mlflow.*}, réservés à MLflow). */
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

    /** Un nom de fichier sûr pour l'archive d'une version. */
    public static String fileName(String name) {
        String safe = name == null ? "model" : name.replaceAll("[^A-Za-z0-9._-]", "_");
        return safe.isBlank() ? "model" : safe;
    }
}

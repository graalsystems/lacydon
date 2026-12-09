package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Les métadonnées d'un pont {@code yarn} (ADR 0054) : ce qui le rend utilisable par un client Hadoop. Dans le
 * modèle, pour que le domaine ({@code BridgeManager}) et l'adaptateur du pont ({@code graal.systems.system.yarn})
 * les lisent sans dépendre l'un de l'autre.
 */
public final class YarnBridgeMetadata {

    public static final String PROJECT = "project_id";
    public static final String IDENTITY = "identity_id";
    public static final String INFRASTRUCTURE = "infrastructure_id";
    public static final String BUCKET = "bucket";
    public static final String INSTANCE_TYPE = "instance_type";

    private YarnBridgeMetadata() {
    }

    /** La valeur d'une métadonnée du pont, rognée ; {@code ""} si absente. */
    public static String get(Bridge bridge, String key) {
        if (bridge == null || bridge.getMetadata() == null || bridge.getMetadata().any() == null) {
            return "";
        }
        Object v = bridge.getMetadata().any().get(key);
        return v == null ? "" : v.toString().trim();
    }
}

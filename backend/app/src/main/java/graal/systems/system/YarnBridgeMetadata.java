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
 * The metadata of a {@code yarn} bridge (ADR 0054): what makes it usable by a Hadoop client. In the
 * model, so that the domain ({@code BridgeManager}) and the bridge adapter ({@code
 * graal.systems.system.yarn})
 * read them without depending on each other.
 */
public final class YarnBridgeMetadata {

    public static final String PROJECT = "project_id";
    public static final String IDENTITY = "identity_id";
    public static final String INFRASTRUCTURE = "infrastructure_id";
    public static final String BUCKET = "bucket";
    public static final String INSTANCE_TYPE = "instance_type";

    /**
     * Labels of the job of an application: its bridge, and the bucket whose keys the run receives. Here
     * too, because the Kubernetes scheduler reads them and an adapter does not depend on another one.
     */
    public static final String LABEL_BRIDGE = "graal.systems/yarn-bridge";
    public static final String LABEL_BUCKET = "graal.systems/yarn-bucket";

    private YarnBridgeMetadata() {
    }

    /** The value of a bridge metadata, trimmed; {@code ""} if absent. */
    public static String get(Bridge bridge, String key) {
        if (bridge == null || bridge.getMetadata() == null || bridge.getMetadata().any() == null) {
            return "";
        }
        Object v = bridge.getMetadata().any().get(key);
        return v == null ? "" : v.toString().trim();
    }
}

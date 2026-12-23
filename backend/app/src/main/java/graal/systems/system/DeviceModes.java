package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.KubernetesTarget;
import graal.systems.core.Target;

/**
 * The two target modes of a device (ADR 0085 §8): {@code kubeconfig} (ADR 0027, push to its
 * apiserver) and {@code agent} (the device listens for its orders on MQTT, the platform never enters
 * the site). The mode lives in {@code target.mode}, a free string of {@link KubernetesTarget}: the
 * {@code agent} mode is an addition, without migration.
 *
 * <p>No {@code isAgent()} method on {@link Device}: Jackson would turn it into an
 * {@code agent} property of the response.</p>
 */
public final class DeviceModes {

    /** The mode of the devices enrolled through {@code POST /api/v1/edge/enroll}. */
    public static final String AGENT = "agent";

    private DeviceModes() {
    }

    /** A target in agent mode: no kubeconfig, no apiserver, no namespace to reach. */
    public static boolean isAgent(Target target) {
        return target instanceof KubernetesTarget kubernetes && AGENT.equalsIgnoreCase(kubernetes.getMode());
    }

    /** A DEVICE in agent mode; an infrastructure never is. */
    public static boolean isAgent(WithTargetAndMetadata targetAndMetadata) {
        return targetAndMetadata instanceof Device device && isAgent(device.getTarget());
    }

    /** The target of a device enrolled by code (agent mode, without kubeconfig). */
    public static KubernetesTarget agentTarget() {
        KubernetesTarget target = new KubernetesTarget();
        target.setMode(AGENT);
        target.setSubtype("edge");
        target.setKubeconfig(null);
        return target;
    }
}

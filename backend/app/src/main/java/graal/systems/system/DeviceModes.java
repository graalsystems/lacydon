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
 * Les deux modes de cible d'un device (ADR 0085 §8) : {@code kubeconfig} (ADR 0027, push vers son
 * apiserver) et {@code agent} (le device écoute ses ordres sur MQTT, la plateforme n'entre jamais sur
 * le site). Le mode vit dans {@code target.mode}, une chaîne libre de {@link KubernetesTarget} : le
 * mode {@code agent} est une addition, sans migration.
 *
 * <p>Pas de méthode {@code isAgent()} sur {@link Device} : Jackson en ferait une propriété
 * {@code agent} de la réponse.</p>
 */
public final class DeviceModes {

    /** Le mode des devices enrôlés par {@code POST /api/v1/edge/enroll}. */
    public static final String AGENT = "agent";

    private DeviceModes() {
    }

    /** Une cible en mode agent : ni kubeconfig, ni apiserver, ni namespace à joindre. */
    public static boolean isAgent(Target target) {
        return target instanceof KubernetesTarget kubernetes && AGENT.equalsIgnoreCase(kubernetes.getMode());
    }

    /** Un DEVICE en mode agent ; une infrastructure ne l'est jamais. */
    public static boolean isAgent(WithTargetAndMetadata targetAndMetadata) {
        return targetAndMetadata instanceof Device device && isAgent(device.getTarget());
    }

    /** La cible d'un device enrôlé par code (mode agent, sans kubeconfig). */
    public static KubernetesTarget agentTarget() {
        KubernetesTarget target = new KubernetesTarget();
        target.setMode(AGENT);
        target.setSubtype("edge");
        target.setKubeconfig(null);
        return target;
    }
}

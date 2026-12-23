package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.Job;

/**
 * The runtime image of a job (type → image, {@code docker_image} of an authorized registry), as
 * the Kubernetes scheduler resolves it ({@code RuntimeImageResolver}). A port so that the edge path
 * (ADR 0085) starts from the SAME image without depending on the Kubernetes adapter.
 */
public interface RuntimeImageAdapter {

    /**
     * @throws graal.systems.core.FeatureDisabledException type without a configured image (501)
     * @throws RuntimeException unauthorized registry (400 {@code IMAGE_REGISTRY_NOT_ALLOWED})
     */
    String resolve(Job job);

    /**
     * The configured image for a logical name of the table ({@code graal.runtime.images.<name>}), empty
     * otherwise. Used by the domain to resolve the BASE of a runtime built by the tenant (ADR 0097) without
     * depending on the Kubernetes adapter.
     */
    default java.util.Optional<String> image(String name) {
        return java.util.Optional.empty();
    }
}

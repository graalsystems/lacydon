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
 * L'image de runtime d'un job (type → image, {@code docker_image} d'un registre autorisé), telle que
 * l'ordonnanceur Kubernetes la résout ({@code RuntimeImageResolver}). Port pour que le chemin edge
 * (ADR 0085) parte de la MÊME image sans dépendre de l'adaptateur Kubernetes.
 */
public interface RuntimeImageAdapter {

    /**
     * @throws graal.systems.core.FeatureDisabledException type sans image configurée (501)
     * @throws RuntimeException registre non autorisé (400 {@code IMAGE_REGISTRY_NOT_ALLOWED})
     */
    String resolve(Job job);

    /**
     * L'image configurée pour un nom logique de la table ({@code graal.runtime.images.<nom>}), vide sinon. Sert
     * au domaine à résoudre la BASE d'un runtime construit par le locataire (ADR 0097) sans dépendre de
     * l'adaptateur Kubernetes.
     */
    default java.util.Optional<String> image(String name) {
        return java.util.Optional.empty();
    }
}

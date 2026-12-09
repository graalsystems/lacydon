package graal.systems.iam.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

/**
 * L'existence d'une ressource du locataire, pour {@code POST /assignments} (2026-10-06) : une affectation
 * n'est posée que sur une ressource qui existe. Les ressources vivent dans les autres contextes
 * (system, meta, iam) : l'implémentation est un pont de {@code graal.systems.app.bridge}, qui lit leurs
 * dépôts sans contrôle de droit — le droit de PARTAGER ({@code /<type>/grant}) est vérifié avant.
 */
public interface ResourceRegistryAdapter {

    /**
     * Vrai si la ressource {@code (resourceType, resourceId)} existe dans le locataire. Un type que le RBAC
     * n'évalue jamais (aucune affectation ne pourrait servir) rend une erreur 400
     * {@code WRONG_TYPE_PARAMETER} qui nomme {@code resource_type}.
     */
    Mono<Boolean> exists(Tenant tenant, String resourceType, String resourceId);
}

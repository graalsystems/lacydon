package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.ResourceUsage;
import reactor.core.publisher.Mono;

/**
 * L'usage courant des ressources d'un locataire (SEC-12) : lu par le contrôle des quotas au lancement
 * d'un run et par l'écran des quotas ({@code GET /quotas}, valeur {@code current}).
 */
public interface ResourceUsageInputPort {

    Mono<ResourceUsage> currentUsage(Tenant tenant);
}

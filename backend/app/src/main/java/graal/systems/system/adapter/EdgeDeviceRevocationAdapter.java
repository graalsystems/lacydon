package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Device;
import reactor.core.publisher.Mono;

/**
 * La révocation d'un device en mode {@code agent} (ADR 0085, dette 61), appelée APRÈS sa suppression :
 * plus aucune commande ne part vers lui, son état désiré est vidé, ses runs ouverts échouent
 * ({@code DEVICE_REVOKED}), sa connexion ouverte au broker est fermée (API de gestion de RabbitMQ).
 */
public interface EdgeDeviceRevocationAdapter {

    Mono<Void> revoke(Tenant tenant, Device device);
}

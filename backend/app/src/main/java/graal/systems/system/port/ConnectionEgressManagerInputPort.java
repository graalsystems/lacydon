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
import graal.systems.system.ConnectionEgressFlow;
import reactor.core.publisher.Flux;

/** {@code GET /connections/egress-flows} : les flux sortants ouverts par les connexions du locataire (2026-11-06). */
public interface ConnectionEgressManagerInputPort {

    /**
     * Une ligne par connexion d'un projet que l'appelant LIT ({@code /project/read}), tous projets confondus ; les
     * jobs qu'elle nomme sont ceux qu'il lit aussi ({@code /job/read} sur le job ou son projet).
     */
    Flux<ConnectionEgressFlow> findEgressFlows(Tenant tenant);
}

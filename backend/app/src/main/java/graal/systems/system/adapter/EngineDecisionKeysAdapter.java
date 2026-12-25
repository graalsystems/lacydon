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
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * Outbound port (ADR 0133): the keys by which a dedicated Trino proves it is the one asking for a decision. Derived from
 * graal-api's signing key and the generation of the engine secrets, never stored.
 */
public interface EngineDecisionKeysAdapter {

    /** The keys accepted from the engine of this warehouse, current generation first; empty when none is. */
    Mono<List<String>> decisionKeys(Tenant tenant, String dataWarehouseId);
}

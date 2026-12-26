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
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * What the objects of a tenant are called (ADR 0137): a definition cites them by identifier, a bundle by name.
 *
 * <p>No right is applied here: the caller of this port never gives a name out before it has checked that the person who
 * asks may read the object. All of them are needed, so that an identifier somebody may not read is still recognised and
 * never leaves.</p>
 */
public interface ProjectInventoryAdapter {

    /**
     * @param kind      as a reference of a bundle writes it
     * @param projectId the project the object belongs to; for a secret, the project it is bound to; {@code null} otherwise
     */
    record Entry(String kind, String id, String name, String projectId) {
    }

    Flux<Entry> entries(Tenant tenant);

    /** What a project holds and a bundle does not carry, by kind, with its number; a kind with nothing is absent. */
    Mono<Map<String, Integer>> heldByProject(Tenant tenant, String projectId);
}

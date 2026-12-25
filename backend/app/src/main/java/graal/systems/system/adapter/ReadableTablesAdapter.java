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
import graal.systems.core.catalog.TableEngine;
import reactor.core.publisher.Mono;

import java.util.Set;

/** The tables of the engines the caller may read (ADR 0131): the catalog's answer, through a bridge. */
public interface ReadableTablesAdapter {

    /** Active tables only; empty set: none. */
    Mono<Set<TableEngine>> readableByCaller(Tenant tenant);
}

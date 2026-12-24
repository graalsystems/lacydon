package graal.systems.meta.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.Database;
import graal.systems.core.Layer;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface DatabaseRepositoryAdapter {

    Flux<Database> findDatabases(Tenant tenant, Layer layer);

    /** The databases of the layer that are in {@code resourceIds} or contain a table that is. */
    Flux<Database> findVisibleDatabases(Tenant tenant, Layer layer, java.util.Set<String> resourceIds);

    Mono<Database> findDatabaseByIdOrName(Tenant tenant, Layer layer, String name);

    Mono<Database> createDatabase(Tenant tenant, Layer layer, Database database);

    Mono<Void> deleteDatabaseById(Tenant tenant, Layer layer, String id);

    Mono<Database> updateDatabase(Tenant tenant, Layer layer, Database database);
}

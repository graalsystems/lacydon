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

/**
 * Deletion of an Iceberg catalog table by graal-api itself (ADR 0117, #446): Polaris removes the entry
 * WITHOUT purging, and graal-api deletes the files later, at a capped rate. Used where graal-api would
 * otherwise compose a {@code DROP TABLE} on a Trino that talks to Polaris directly (Trino always purges on
 * DROP on a REST catalog, and Polaris now refuses any purge).
 */
public interface IcebergTableDropAdapter {

    /** Polaris is the catalog ({@code graal.iceberg.catalog=rest}) and purges go through graal-api. */
    boolean handlesDrops();

    /** Deletes {@code table} from the tenant's namespace if it exists, then queues its purge. */
    Mono<Void> dropTable(Tenant tenant, String table, String requestedBy);
}

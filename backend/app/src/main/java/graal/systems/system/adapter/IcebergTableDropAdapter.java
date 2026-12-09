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
 * La suppression d'une table du catalogue Iceberg par graal-api lui-même (ADR 0117, #446) : Polaris supprime
 * l'entrée SANS purger, et graal-api efface les fichiers plus tard, à débit plafonné. Sert là où graal-api
 * composerait sinon un {@code DROP TABLE} chez un Trino qui parle à Polaris en direct (Trino purge toujours au
 * DROP sur un catalogue REST, et Polaris refuse désormais toute purge).
 */
public interface IcebergTableDropAdapter {

    /** Polaris est le catalogue ({@code graal.iceberg.catalog=rest}) et les purges passent par graal-api. */
    boolean handlesDrops();

    /** Supprime {@code table} du namespace du locataire s'il existe, puis met sa purge en file. */
    Mono<Void> dropTable(Tenant tenant, String table, String requestedBy);
}

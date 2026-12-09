package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.catalog.EngineTable;
import graal.systems.system.DataConnection;

import java.util.List;

/**
 * La récolte d'un catalogue EXTERNE pour le catalogue de gouvernance (ADR 0106, lot H2b) : les tables d'une connexion
 * publiée ({@code catalog_sync}), en lecture seule. Implémentée par la sonde qui sait parler à la source (métastore
 * Hive) ; appelée hors de la boucle d'événements (bloquante).
 */
public interface CatalogHarvestAdapter {

    boolean supports(String type);

    /** Au plus {@code max} tables (une de plus signale une liste tronquée), toutes bases confondues. */
    List<EngineTable> harvest(DataConnection connection, String secret, int max);
}

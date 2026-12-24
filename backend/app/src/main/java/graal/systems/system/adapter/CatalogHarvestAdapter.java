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
 * The harvest of an EXTERNAL catalog for the governance catalog (ADR 0106, lot H2b): the tables of a
 * published connection ({@code catalog_sync}), read-only. Implemented by the probe that knows how to talk to
 * the source (Hive metastore); called off the event loop (blocking).
 */
public interface CatalogHarvestAdapter {

    boolean supports(String type);

    /** At most {@code max} tables (one more signals a truncated list), all databases together. */
    List<EngineTable> harvest(DataConnection connection, String secret, int max);
}

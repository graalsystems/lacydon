package graal.systems.core.extension;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.catalog.TableEngine;

import java.util.Set;

/**
 * A read of a table of the lake, about to happen.
 *
 * @param reader       who reads
 * @param tableId      the identifier of the table in the catalog; {@code null} when the catalog does not know it yet
 * @param table        its full name in the engine
 * @param columns      the columns read; empty: the engine did not say, or all of them (files)
 * @param via          through the SQL engine, or by opening the files
 * @param restrictions what was applied to this read
 * @param warehouseId  the engine, for {@link Via#ENGINE}
 * @param queryId      the identifier of the query in the engine, for {@link Via#ENGINE}
 * @param runId        the run that opened the files, for {@link Via#FILES}, when there is one
 */
public record LakeTableAccess(LakeReader reader, String tableId, TableEngine table, Set<String> columns, Via via,
                              LakeRestrictions restrictions, String warehouseId, String queryId, String runId) {

    public enum Via {
        ENGINE,
        FILES
    }

    public LakeTableAccess {
        columns = columns == null ? Set.of() : Set.copyOf(columns);
    }
}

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

import java.util.List;

/**
 * A table of the lake about to be read.
 *
 * @param tableId its identifier in the catalog; {@code null} when the catalog does not know it yet
 * @param engine  its full name in the engine
 * @param columns what the platform knows of its columns: those the engine names, or else every column the catalog has ever
 *                known, since an old file still holds a column that is gone. A name appears twice, with two
 *                classifications, when the catalog holds two columns the engine does not tell apart: both apply
 * @param uuid    the identity the table carries in its own metadata (Iceberg), which a rename keeps and a table created again
 *                under the same name does not have; {@code null} when it is not known
 */
public record LakeTable(String tableId, TableEngine engine, List<LakeColumn> columns, String uuid) {

    public LakeTable {
        columns = List.copyOf(columns);
    }

    /** A table whose own identity is not known. */
    public LakeTable(String tableId, TableEngine engine, List<LakeColumn> columns) {
        this(tableId, engine, columns, null);
    }
}

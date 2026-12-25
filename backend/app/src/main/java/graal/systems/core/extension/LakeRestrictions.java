package graal.systems.core.extension;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.List;
import java.util.Map;

/**
 * What a reader sees of a table: SQL expressions of the engine (Trino).
 *
 * @param rowFilters  boolean expressions over the columns of the table; a row is returned when ALL of them are true
 * @param columnMasks by column name, the expression returned instead of the column; it must have the type of the column
 */
public record LakeRestrictions(List<String> rowFilters, Map<String, String> columnMasks) {

    /** The table as it is. */
    public static final LakeRestrictions NONE = new LakeRestrictions(List.of(), Map.of());

    public LakeRestrictions {
        rowFilters = List.copyOf(rowFilters);
        columnMasks = Map.copyOf(columnMasks);
    }

    public boolean isEmpty() {
        return this.rowFilters.isEmpty() && this.columnMasks.isEmpty();
    }
}

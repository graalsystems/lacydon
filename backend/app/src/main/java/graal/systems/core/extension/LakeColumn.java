package graal.systems.core.extension;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * A column of a table of the lake.
 *
 * @param name           its name in the engine
 * @param type           its type as the engine writes it ({@code decimal(10,2)}) when the engine is asking, otherwise as the
 *                       catalog knows it; {@code null} when neither says
 * @param classification the classification of the catalog ({@code public}, {@code internal}, {@code confidential},
 *                       {@code sensitive}, {@code pii}); {@code null}: not classified
 * @param catalogued     false when the engine names a column that the catalog does not know (added since the last
 *                       synchronization): its classification is not "none", it is unknown
 * @param fieldId        its identity inside the table that carries {@link LakeTable#uuid()} (Iceberg field id), which a rename
 *                       keeps; {@code null} when it is not known
 */
public record LakeColumn(String name, String type, String classification, boolean catalogued, Integer fieldId) {

    /** A column whose own identity is not known. */
    public LakeColumn(String name, String type, String classification, boolean catalogued) {
        this(name, type, classification, catalogued, null);
    }
}

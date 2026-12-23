package graal.systems.core.catalog;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * A column of the TECHNICAL catalog (the Iceberg schema): Iceberg field id, name, normalized
 * type ({@code long}, {@code decimal(10,2)}, {@code list<string>}…), type as Trino reads it
 * ({@code bigint}…), required or not, position (starting at 0) and documentation.
 */
public record EngineColumn(int fieldId, String name, String type, String trinoType, boolean required, int position, String doc) {
}

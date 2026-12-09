package graal.systems.core.catalog;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Une colonne du catalogue TECHNIQUE (le schéma Iceberg) : identifiant de champ Iceberg, nom, type
 * normalisé ({@code long}, {@code decimal(10,2)}, {@code list<string>}…), type tel que Trino le lit
 * ({@code bigint}…), obligatoire ou non, position (à partir de 0) et documentation.
 */
public record EngineColumn(int fieldId, String name, String type, String trinoType, boolean required, int position, String doc) {
}

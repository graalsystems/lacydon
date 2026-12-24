package graal.systems.core.catalog;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Where the engine finds a table: the Trino catalog ({@code iceberg}), the Iceberg namespace (= the Trino
 * schema, {@code t_<tenant>}) and the name. Set by the synchronization, NEVER by a PATCH: it designates
 * what the preview, snapshots and statistics will read.
 */
public record TableEngine(String catalog, String namespace, String name) {

    /** The full name as typed in SQL: {@code iceberg.t_energie_demo.ventes}. */
    public String qualifiedName() {
        return this.catalog + "." + this.namespace + "." + this.name;
    }

    /** The same, each part between double quotes (inner quotes doubled): safe inside SQL text. */
    public String quotedName() {
        return quote(this.catalog) + "." + quote(this.namespace) + "." + quote(this.name);
    }

    static String quote(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }
}

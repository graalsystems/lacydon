package graal.systems.core.catalog;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Où le moteur trouve une table : le catalogue Trino ({@code iceberg}), le namespace Iceberg (= le schéma
 * Trino, {@code t_<locataire>}) et le nom. Posé par la synchronisation, JAMAIS par un PATCH : il désigne
 * ce que l'aperçu, les snapshots et les statistiques liront.
 */
public record TableEngine(String catalog, String namespace, String name) {

    /** Le nom complet tel qu'on le tape en SQL : {@code iceberg.t_energie_demo.ventes}. */
    public String qualifiedName() {
        return this.catalog + "." + this.namespace + "." + this.name;
    }

    /** Le même, chaque partie entre guillemets doubles (les guillemets internes doublés) : sûr dans un texte SQL. */
    public String quotedName() {
        return quote(this.catalog) + "." + quote(this.namespace) + "." + quote(this.name);
    }

    static String quote(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }
}

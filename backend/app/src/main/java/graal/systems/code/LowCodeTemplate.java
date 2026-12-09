package graal.systems.code;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.JsonNode;

import java.util.List;

/**
 * Un gabarit de la galerie low-code (2026-10-06) : un DAG dont certaines valeurs sont des emplacements
 * {@code {{ nom }}}, et la description de ses paramètres. La forme de la métadonnée est celle du legacy
 * ({@code name}, {@code description}, {@code parameters[name, type, description, example]}), seule la
 * source change : la galerie est livrée avec graal-api au lieu d'être synchronisée depuis un dépôt GitHub
 * figé (ADR 0009).
 *
 * @param name        identifiant stable du gabarit (segment de chemin)
 * @param version     version, comparée numériquement segment par segment ({@code 1.10.0 > 1.9.0})
 * @param description ce que fait le DAG rendu
 * @param parameters  les valeurs à fournir au rendu, toutes obligatoires
 * @param dag         le DAG à remplir
 */
public record LowCodeTemplate(String name, String version, String description, List<Parameter> parameters, JsonNode dag) {

    /**
     * @param type {@code string}, {@code integer}, {@code number}, {@code boolean} ou {@code array}
     */
    public record Parameter(String name, String type, String description, JsonNode example) {
    }
}

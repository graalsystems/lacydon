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
 * A template of the low-code gallery (2026-10-06): a DAG in which some values are placeholders
 * {@code {{ name }}}, and the description of its parameters. The metadata has the shape of the legacy one
 * ({@code name}, {@code description}, {@code parameters[name, type, description, example]}), only the
 * source changes: the gallery is shipped with graal-api instead of being synchronized from a frozen
 * GitHub repository (ADR 0009).
 *
 * @param name        stable identifier of the template (path segment)
 * @param version     version, compared numerically segment by segment ({@code 1.10.0 > 1.9.0})
 * @param description what the rendered DAG does
 * @param parameters  the values to provide at rendering, all mandatory
 * @param dag         the DAG to fill
 */
public record LowCodeTemplate(String name, String version, String description, List<Parameter> parameters, JsonNode dag) {

    /**
     * @param type {@code string}, {@code integer}, {@code number}, {@code boolean} ou {@code array}
     */
    public record Parameter(String name, String type, String description, JsonNode example) {
    }
}

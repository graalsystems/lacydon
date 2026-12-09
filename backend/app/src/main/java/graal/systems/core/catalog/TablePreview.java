package graal.systems.core.catalog;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/** Un échantillon des lignes d'une table, lu par le Trino de la plateforme sous l'identité de l'appelant. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TablePreview(@JsonProperty("qualified_name") String qualifiedName, int limit, List<Column> columns,
                           List<List<Object>> rows, boolean truncated) {

    public record Column(String name, String type) {
    }
}

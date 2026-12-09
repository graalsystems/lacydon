package graal.systems.meta;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Une table ou une colonne à laquelle un terme est rattaché ; {@code field} vide pour une table. */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record GlossaryTermAsset(String kind, @JsonProperty("layer_id") String layerId, String layer, String database, String table,
                                String field, @JsonProperty("qualified_name") String qualifiedName) {
}

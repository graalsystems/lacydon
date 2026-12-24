package graal.systems.meta;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** A table or column to which a term is attached; {@code field} empty for a table. */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record GlossaryTermAsset(String kind, @JsonProperty("layer_id") String layerId, String layer, String database, String table,
                                String field, @JsonProperty("qualified_name") String qualifiedName,
                                @JsonIgnore String databaseId, @JsonIgnore String tableId) {
}

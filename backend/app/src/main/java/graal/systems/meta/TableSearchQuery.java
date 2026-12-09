package graal.systems.meta;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.List;

/**
 * Une recherche dans le catalogue (GET /tables et /tables/facets) : texte, filtres de facettes, et les
 * couches LISIBLES par l'appelant — le filtre RBAC entre dans la requête SQL, AVANT la limite.
 */
public record TableSearchQuery(String search, String layer, String format, String tag, String owner, String certification,
                               String quality, String classification, String column, boolean includeDropped,
                               List<String> readableLayerIds) {

    public TableSearchQuery withReadableLayers(List<String> ids) {
        return new TableSearchQuery(this.search, this.layer, this.format, this.tag, this.owner, this.certification, this.quality,
                this.classification, this.column, this.includeDropped, ids);
    }

    public static TableSearchQuery text(String search) {
        return new TableSearchQuery(search, null, null, null, null, null, null, null, null, false, List.of());
    }
}

package graal.systems.meta;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.security.rbac.GrantedResources;

/**
 * A search in the catalog (GET /tables and /tables/facets): text, facet filters, and what the
 * caller CAN READ (layers, databases, tables) — the RBAC filter goes into the SQL query, BEFORE the limit.
 */
public record TableSearchQuery(String search, String layer, String format, String tag, String owner, String certification,
                               String quality, String classification, String column, boolean includeDropped,
                               GrantedResources readable) {

    public TableSearchQuery withReadable(GrantedResources granted) {
        return new TableSearchQuery(this.search, this.layer, this.format, this.tag, this.owner, this.certification, this.quality,
                this.classification, this.column, this.includeDropped, granted);
    }

    public static TableSearchQuery text(String search) {
        return new TableSearchQuery(search, null, null, null, null, null, null, null, null, false, GrantedResources.NONE);
    }
}

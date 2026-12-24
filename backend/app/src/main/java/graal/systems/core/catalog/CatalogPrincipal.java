package graal.systems.core.catalog;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Set;

/**
 * An owner or steward of the catalog: a user or a group of the tenant (2026-10-19).
 * {@code type} is a closed list; the existence of the principal is not checked here (a group may
 * come from a federated identity provider).
 */
public record CatalogPrincipal(String type, String id) {

    public static final String USER = "user";
    public static final String GROUP = "group";
    public static final Set<String> TYPES = Set.of(USER, GROUP);

    /** {@code user:<id>} — the form used by facets and search filters. */
    public String key() {
        return this.type + ":" + this.id;
    }
}

package graal.systems.meta;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The per-facet counts of a search ({@code TableSearchFacets} schema), on readable tables only. */
public record TableSearchFacets(long total, Map<String, List<FacetCount>> facets) {

    public static final List<String> NAMES = List.of("layer", "format", "tag", "owner", "certification", "quality", "classification");

    public record FacetCount(String value, long count) {
    }

    public static TableSearchFacets empty() {
        Map<String, List<FacetCount>> facets = new LinkedHashMap<>();
        NAMES.forEach(n -> facets.put(n, List.of()));
        return new TableSearchFacets(0, facets);
    }
}

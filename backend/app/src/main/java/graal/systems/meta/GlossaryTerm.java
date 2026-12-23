package graal.systems.meta;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import graal.systems.core.catalog.CatalogPrincipal;
import lombok.Data;

import java.time.Instant;
import java.util.List;

/** A term of the tenant's business glossary (2026-10-19): name unique in the tenant, synonyms, owner. */
@Data
public class GlossaryTerm {
    private String id;
    private String name;
    private String description;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<String> synonyms;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private CatalogPrincipal owner;
    private Instant created;
    private Instant updated;
}

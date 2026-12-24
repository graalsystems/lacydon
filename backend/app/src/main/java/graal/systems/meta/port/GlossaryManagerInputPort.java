package graal.systems.meta.port;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.meta.GlossaryTerm;
import graal.systems.meta.GlossaryTermAsset;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** The tenant's business glossary: read {@code /catalog/read}, write {@code /catalog/edit}, on the TENANT. */
public interface GlossaryManagerInputPort {

    Flux<GlossaryTerm> findTerms(Tenant tenant, String search, int limit);

    Mono<GlossaryTerm> findTermById(Tenant tenant, String id);

    Mono<GlossaryTerm> createTerm(Tenant tenant, GlossaryTerm term);

    Mono<GlossaryTerm> updateTerm(Tenant tenant, GlossaryTerm oldTerm, GlossaryTerm newTerm);

    Mono<GlossaryTerm> deleteTerm(Tenant tenant, String id);

    /** The attached tables and columns that the caller reads (read permission of THEIR layer). */
    Flux<GlossaryTermAsset> findAssets(Tenant tenant, String id);

    /**
     * ADR 0105, lot H9: the import of an Apache Atlas glossary ({@code /catalog/edit} on the tenant, checked BEFORE the
     * body is read). Dry run by default; applied, creates the missing terms and keeps those with the same name.
     */
    Mono<java.util.Map<String, Object>> importAtlas(Tenant tenant, Mono<tools.jackson.databind.JsonNode> body);
}

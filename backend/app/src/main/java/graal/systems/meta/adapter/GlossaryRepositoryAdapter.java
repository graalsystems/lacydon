package graal.systems.meta.adapter;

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

import java.util.Collection;

/** The tenant's business glossary ({@code s_meta.glossary_term} and its links). */
public interface GlossaryRepositoryAdapter {

    Flux<GlossaryTerm> findTerms(Tenant tenant, String search, int limit);

    Mono<GlossaryTerm> findTermById(Tenant tenant, String id);

    Mono<GlossaryTerm> findTermByName(Tenant tenant, String name);

    /** Those of the identifiers that exist in the tenant. */
    Flux<GlossaryTerm> findTermsByIds(Tenant tenant, Collection<String> ids);

    Mono<GlossaryTerm> createTerm(Tenant tenant, GlossaryTerm term);

    Mono<GlossaryTerm> updateTerm(Tenant tenant, GlossaryTerm term);

    /** Deletes the term; its links go in cascade. 404 (NothingWritten) if it does not exist. */
    Mono<Void> deleteTerm(Tenant tenant, String id);

    /** The attached tables and columns, each with the identifier of its layer (then filtered by permission). */
    Flux<GlossaryTermAsset> findAssets(Tenant tenant, String termId);
}

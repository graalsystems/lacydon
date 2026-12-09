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

/** Le glossaire métier du locataire ({@code s_meta.glossary_term} et ses liaisons). */
public interface GlossaryRepositoryAdapter {

    Flux<GlossaryTerm> findTerms(Tenant tenant, String search, int limit);

    Mono<GlossaryTerm> findTermById(Tenant tenant, String id);

    Mono<GlossaryTerm> findTermByName(Tenant tenant, String name);

    /** Ceux des identifiants qui existent dans le locataire. */
    Flux<GlossaryTerm> findTermsByIds(Tenant tenant, Collection<String> ids);

    Mono<GlossaryTerm> createTerm(Tenant tenant, GlossaryTerm term);

    Mono<GlossaryTerm> updateTerm(Tenant tenant, GlossaryTerm term);

    /** Supprime le terme ; ses liaisons partent en cascade. 404 (NothingWritten) s'il n'existe pas. */
    Mono<Void> deleteTerm(Tenant tenant, String id);

    /** Les tables et colonnes rattachées, chacune avec l'identifiant de sa couche (filtré ensuite par droit). */
    Flux<GlossaryTermAsset> findAssets(Tenant tenant, String termId);
}

package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.SearchDocument;
import graal.systems.system.SearchHit;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * La recherche globale. Depuis l'ADR 0043, elle lit les tables SOURCES (PostgreSQL plein texte) : il
 * n'y a plus d'index à tenir, et les écritures ({@code save}, {@code update}, {@code delete},
 * {@code indexAll}), que les gestionnaires appellent en effet de bord, ne font rien.
 */
public interface SearchOperationAdapter {

    /**
     * Les objets du locataire dont le nom ou la description répond à {@code query}, du plus pertinent
     * au moins pertinent, {@code limit} au plus. AUCUN filtre de droit ici : c'est au domaine
     * ({@code SearchManager}) de retirer ce que l'appelant ne peut pas lire.
     */
    Flux<SearchHit> findByQuery(Tenant tenant, String query, int limit);

    Mono<Void> indexAll(Tenant tenant);

    Mono<Void> delete(SearchDocument searchDocument);

    Mono<Void> save(SearchDocument searchDocument);

    Mono<Void> save(Tenant tenant, Object object);

    Mono<Void> update(SearchDocument searchDocument);

    Mono<Void> delete(Tenant tenant, Object object);

    Mono<Void> update(Tenant tenant, Object object);
}

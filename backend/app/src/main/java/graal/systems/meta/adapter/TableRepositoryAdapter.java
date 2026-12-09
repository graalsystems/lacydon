package graal.systems.meta.adapter;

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

import graal.systems.core.Database;
import graal.systems.core.Layer;
import graal.systems.core.Table;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface TableRepositoryAdapter {

    Flux<Table> findTables(Tenant tenant, Layer layer, Database database);

    Mono<Table> findTableByIdOrName(Tenant tenant, Layer layer, Database database, String idOrName);

    Mono<Table> createTable(Tenant tenant, Layer layer, Database database, Table table);

    Mono<Void> deleteTableByIdOrName(Tenant tenant, Layer layer, Database database, String idOrName);

    Mono<Table> updateTable(Tenant tenant, Layer layer, Database database, Table table);

    /**
     * F5.3 (lot L07), refait le 2026-10-19 : recherche plein texte et sous-chaîne (nom, nom technique,
     * description, tags, termes de glossaire, noms de colonnes) avec filtres de facettes. Le filtre RBAC
     * ({@code query.readableLayerIds()}) est DANS la requête : la limite s'applique aux tables lisibles.
     */
    Flux<graal.systems.meta.TableSearchResult> searchTables(Tenant tenant, graal.systems.meta.TableSearchQuery query, int limit);

    /** Les comptes par facette des tables que {@link #searchTables} trouverait, sans limite. */
    Mono<graal.systems.meta.TableSearchFacets> facets(Tenant tenant, graal.systems.meta.TableSearchQuery query);

    /**
     * Écrit SEULEMENT les colonnes techniques (format, emplacement, propriétés, référence moteur, état,
     * métadonnées) : la synchronisation ne réécrit jamais la description ni la gouvernance, qu'un
     * utilisateur peut modifier au même moment.
     */
    Mono<Table> updateTechnical(Tenant tenant, Database database, Table table);
}

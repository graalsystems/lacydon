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

import graal.systems.core.Layer;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface MetaRepositoryAdapter {

    Flux<Layer> findLayers(Tenant tenant);

    Mono<Layer> findLayerById(Tenant tenant, String id);

    /** Un champ d'une table du catalogue. */
    record CatalogField(String name, String type, Boolean nullable) {
    }

    /**
     * Une table à inscrire au catalogue (F5.3, lot L07) : couche, base et table désignées par leur
     * NOM TECHNIQUE, créées si elles manquent ; champs ajoutés ou retypés, jamais retirés (un run
     * qui ne lit qu'une partie d'un jeu n'efface pas sa description).
     */
    record CatalogEntry(String layer, String database, String table, String description, String format, String uri,
                        java.util.List<CatalogField> fields, java.util.Map<String, Object> metadata) {
    }

    /** Inscrit ou met à jour une table, sous l'identité de la plateforme. */
    default Mono<Void> syncTable(Tenant tenant, CatalogEntry entry) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("catalog.sync"));
    }

    /**
     * 2026-10-19 : demande une réconciliation du catalogue avec le catalogue technique (Iceberg) — sans
     * l'attendre. Appelée en fin de TOUT run : une table écrite par Trino, Spark ou PyIceberg entre au
     * catalogue même si le run n'a imprimé aucun artefact.
     */
    default Mono<Void> requestTechnicalSync(Tenant tenant) {
        return Mono.empty();
    }

    /** Une couche du catalogue, vue par la plateforme : son identifiant et ses tables ({@code base|table}). */
    record CatalogLayerView(String layerId, java.util.Set<String> tables) {
    }

    /** La couche de nom technique {@code technicalName}, sans contrôle de droit ; vide si elle n'existe pas. */
    default Mono<CatalogLayerView> catalogLayer(Tenant tenant, String technicalName) {
        return Mono.empty();
    }
}

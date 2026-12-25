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

import graal.systems.core.Tenant;
import graal.systems.core.Layer;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface LayerRepositoryAdapter {

    Flux<Layer> findLayers(Tenant tenant);

    Mono<Layer> findLayerByIdOrName(Tenant tenant, String idOrName);

    /** The layers that are in {@code resourceIds} or contain a database or a table that is: the path to what is granted. */
    Flux<Layer> findVisibleLayers(Tenant tenant, java.util.Set<String> resourceIds);

    /**
     * The ancestors, nearest first, of a catalog resource designated by its id (a layer has none, a database its
     * layer, a table its database and layer); empty if no layer, database or table of the tenant has this id.
     */
    Mono<java.util.List<String>> findCatalogAncestors(Tenant tenant, String resourceId);

    Mono<Layer> createLayer(Tenant tenant, Layer layer);

    Mono<Void> deleteLayerByIdOrName(Tenant tenant, String idOrName);

    Mono<Layer> updateLayer(Tenant tenant, Layer Layer);
}

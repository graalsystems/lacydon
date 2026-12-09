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

    Mono<Layer> createLayer(Tenant tenant, Layer layer);

    Mono<Void> deleteLayerByIdOrName(Tenant tenant, String idOrName);

    Mono<Layer> updateLayer(Tenant tenant, Layer Layer);
}

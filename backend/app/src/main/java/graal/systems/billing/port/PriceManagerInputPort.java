package graal.systems.billing.port;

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

import graal.systems.billing.Price;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface PriceManagerInputPort {

    Flux<Price> findPrices(Tenant tenant);

    Mono<Price> findPriceByPriceId(Tenant tenant, String id);

    Mono<Price> createPrice(Tenant tenant, Price price);

    Mono<Price> updatePrice(Tenant tenant, Price oldPrice, Price newPrice);

    Mono<Price> deletePriceByPriceId(Tenant tenant, String priceId);

    Mono<Void> syncPrices();
}

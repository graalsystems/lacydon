package graal.systems.billing.adapter;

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

public interface PriceRepositoryAdapter {

    Flux<Price> findPrices(Tenant tenant);

    Flux<Price> findAllPrices();

    Mono<Price> findPriceById(Tenant tenant, String id);

    Mono<Price> createPrice(Tenant tenant, Price price);

    Mono<Void> deletePriceById(Tenant tenant, String priceId);

    Mono<Price> updatePrice(Tenant tenant, Price price);

    /**
     * True if the product (type, reference) of this price carries usage for a tenant that has an
     * active subscription (status absent or other than canceled): {@code CostManager} derives that
     * tenant's costs from it, and removing or renaming it would make them drop to zero without a word.
     */
    Mono<Boolean> isPriceInUse(Price price);

    /** Does ANOTHER price already carry this product? {@code CostManager} indexes prices by product. */
    Mono<Boolean> existsOtherPriceForProduct(Price price);

}

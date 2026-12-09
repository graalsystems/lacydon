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
     * Vrai si le produit (type, référence) de ce prix porte de l'usage chez un locataire qui a un
     * abonnement actif (statut absent ou autre que résilié) : {@code CostManager} en tire les coûts
     * de ce locataire, le retirer ou le renommer les ferait tomber à zéro sans un mot.
     */
    Mono<Boolean> isPriceInUse(Price price);

    /** Un AUTRE prix porte-t-il déjà ce produit ? {@code CostManager} indexe les prix par produit. */
    Mono<Boolean> existsOtherPriceForProduct(Price price);

}

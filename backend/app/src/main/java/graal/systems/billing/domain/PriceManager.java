package graal.systems.billing.domain;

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
import graal.systems.billing.StandardErrorCodes;
import graal.systems.billing.adapter.PriceRepositoryAdapter;
import graal.systems.billing.port.PriceManagerInputPort;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class PriceManager implements PriceManagerInputPort {

    private final graal.systems.security.rbac.RbacService rbacService;

    private final PriceRepositoryAdapter priceRepositoryAdapter;
    private final InstantFactory instantFactory;

    /**
     * The PLATFORM administrator (2026-10-03). Before: any token whose {@code iss} ends with
     * {@code realms/admin} — including an Application or a job identity of the {@code graal-admin}
     * tenant, without the {@code platform-admin} role. Guard: {@code PlatformAdministratorOnlyTest}.
     */
    private Mono<Boolean> isAdmin() {
        return this.rbacService.isPlatformAdministrator();
    }

    @Override
    public Flux<Price> findPrices(Tenant tenant) {
        return isAdmin().flatMapMany(isAdmin -> isAdmin ? this.priceRepositoryAdapter.findAllPrices() : this.priceRepositoryAdapter.findPrices(tenant));
    }

    @Override
    public Mono<Price> findPriceByPriceId(Tenant tenant, String id) {
        return this.priceRepositoryAdapter.findPriceById(tenant, id);
    }

    @Override
    public Mono<Price> createPrice(Tenant tenant, Price price) {
        return isAdmin().flatMap(isAdmin -> {
            if (isAdmin) {
                Instant now = this.instantFactory.now();
                price.setId(UUID.randomUUID().toString());
                price.setCreated(now);
                // A single price per product (2026-10-06, debt 60): CostManager indexes the grid by
                // (type, reference) and would throw on a duplicate. Same 400 as the PATCH; the unique index
                // `price_product_unique` also refuses it in the database (concurrent creations).
                if (price.getProductType() == null || price.getProductReference() == null || price.getProductReference().isBlank()) {
                    return Mono.<Price>error(StandardErrorCodes.PRICE_INVALID.wrapAsException(price.getId(),
                            "product_type and product_reference are mandatory"));
                }
                return this.priceRepositoryAdapter.existsOtherPriceForProduct(price)
                        .flatMap(taken -> taken
                                ? Mono.<Price>error(StandardErrorCodes.PRICE_INVALID.wrapAsException(price.getId(),
                                "another price already exists for this product"))
                                : this.priceRepositoryAdapter.createPrice(tenant, price));
            }
            return Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException());
        });
    }

    @Override
    public Mono<Void> syncPrices() {
        return isAdmin().flatMap(isAdmin -> {
//            if (isAdmin) {
//                return this.localPriceRepositoryAdapter.findAllPrices().collectList().then();
//            }
            return Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException());
        });
    }

    /**
     * {@code PATCH /prices/{id}} (2026-10-06, `feat/501-facturation`; 501 through the contract fallback
     * before). The grid is GLOBAL: platform administrator only, like creation.
     * Id and creation date immutable; amount positive or zero, in a currency; the
     * product (type, reference) does not change as long as subscribed tenants consume it — their
     * costs would lose their price — and cannot join another one already priced
     * ({@code CostManager} indexes the grid by product).
     */
    @Override
    public Mono<Price> updatePrice(Tenant tenant, Price oldPrice, Price newPrice) {
        return isAdmin().flatMap(isAdmin -> {
            if (!isAdmin) {
                return Mono.<Price>error(StandardErrorCodes.UNAUTHORIZED.wrapAsException());
            }
            String invalid = invalidPatch(oldPrice, newPrice);
            if (invalid != null) {
                return Mono.<Price>error(StandardErrorCodes.PRICE_INVALID.wrapAsException(oldPrice.getId(), invalid));
            }
            boolean productChanged = newPrice.getProductType() != oldPrice.getProductType()
                    || !newPrice.getProductReference().equals(oldPrice.getProductReference());
            if (!productChanged) {
                return this.priceRepositoryAdapter.updatePrice(tenant, newPrice);
            }
            return this.priceRepositoryAdapter.isPriceInUse(oldPrice)
                    .flatMap(inUse -> inUse
                            ? Mono.<Price>error(StandardErrorCodes.PRICE_IN_USE.wrapAsException(oldPrice.getId()))
                            : this.priceRepositoryAdapter.existsOtherPriceForProduct(newPrice)
                            .flatMap(taken -> taken
                                    ? Mono.<Price>error(StandardErrorCodes.PRICE_INVALID.wrapAsException(oldPrice.getId(),
                                    "another price already exists for this product"))
                                    : this.priceRepositoryAdapter.updatePrice(tenant, newPrice)));
        });
    }

    /** The reason for refusing a patched price, or {@code null}. */
    static String invalidPatch(Price oldPrice, Price newPrice) {
        if (!java.util.Objects.equals(oldPrice.getId(), newPrice.getId())) {
            return "id can not be changed";
        }
        if (!java.util.Objects.equals(oldPrice.getCreated(), newPrice.getCreated())) {
            return "created can not be changed";
        }
        if (newPrice.getAmount() == null || newPrice.getAmount().isNegative()) {
            return "amount is mandatory and can not be negative";
        }
        if (newPrice.getProductType() == null || newPrice.getProductReference() == null || newPrice.getProductReference().isBlank()) {
            return "product_type and product_reference are mandatory";
        }
        return null;
    }

    /**
     * {@code DELETE /prices/{id}} (2026-10-06). Platform administrator only; a price whose
     * product carries usage for a subscribed tenant (status not canceled) is REFUSED (400
     * {@code PRICE_IN_USE}): their costs would drop to zero. The same guard is replayed in the
     * {@code delete} itself (race with a usage written in the meantime). Absent: empty, hence 404.
     */
    @Override
    public Mono<Price> deletePriceByPriceId(Tenant tenant, String priceId) {
        return isAdmin().flatMap(isAdmin -> {
            if (!isAdmin) {
                return Mono.<Price>error(StandardErrorCodes.UNAUTHORIZED.wrapAsException());
            }
            return this.priceRepositoryAdapter.findPriceById(tenant, priceId)
                    .flatMap(price -> this.priceRepositoryAdapter.isPriceInUse(price)
                            .flatMap(inUse -> inUse
                                    ? Mono.<Price>error(StandardErrorCodes.PRICE_IN_USE.wrapAsException(priceId))
                                    : this.priceRepositoryAdapter.deletePriceById(tenant, priceId).thenReturn(price)));
        });
    }
}

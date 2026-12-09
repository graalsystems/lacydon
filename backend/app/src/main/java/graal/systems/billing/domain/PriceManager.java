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
     * L'administrateur de la PLATEFORME (2026-10-03). Avant : tout jeton dont {@code iss} finit par
     * {@code realms/admin} — une Application ou une identité de job du locataire {@code graal-admin}
     * comprises, sans le rôle {@code platform-admin}. Garde : {@code PlatformAdministratorOnlyTest}.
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
                // Un seul prix par produit (2026-10-06, dette 60) : CostManager indexe la grille par
                // (type, référence) et lèverait sur un doublon. Même 400 que le PATCH ; l'index unique
                // `price_product_unique` le refuse aussi dans la base (créations concurrentes).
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
     * {@code PATCH /prices/{id}} (2026-10-06, `feat/501-facturation` ; 501 par le repli du contrat
     * avant). La grille est GLOBALE : administrateur de la plateforme seul, comme la création.
     * Identifiant et date de création immuables ; montant positif ou nul, dans une devise ; le
     * produit (type, référence) ne change pas tant que des locataires abonnés en consomment — leurs
     * coûts perdraient leur prix — et ne peut pas en rejoindre un autre déjà tarifé
     * ({@code CostManager} indexe la grille par produit).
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

    /** La raison du refus d'un prix patché, ou {@code null}. */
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
     * {@code DELETE /prices/{id}} (2026-10-06). Administrateur de la plateforme seul ; un prix dont le
     * produit porte de l'usage chez un locataire abonné (statut non résilié) est REFUSÉ (400
     * {@code PRICE_IN_USE}) : ses coûts tomberaient à zéro. La même garde est rejouée dans le
     * {@code delete} lui-même (course avec un usage écrit entre-temps). Absent : vide, donc 404.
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

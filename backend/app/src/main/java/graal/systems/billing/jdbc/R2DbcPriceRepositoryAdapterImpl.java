package graal.systems.billing.jdbc;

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

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import graal.systems.billing.Constants;
import graal.systems.billing.Price;
import graal.systems.core.ProductType;
import graal.systems.billing.StandardErrorCodes;
import graal.systems.billing.adapter.PriceRepositoryAdapter;
import graal.systems.core.NothingWrittenException;
import graal.systems.core.Tenant;
import graal.systems.core.json.JsonUtils;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import javax.money.Monetary;
import javax.money.MonetaryAmount;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Locale;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcPriceRepositoryAdapterImpl implements PriceRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, Price> priceMapper = (row, meta) -> {
        Price price = new Price();
        price.setId(row.get("id", String.class));

        MonetaryAmount amount = Monetary.getDefaultAmountFactory()
                .setCurrency(Monetary.getCurrency(row.get("currency", String.class).toUpperCase(Locale.ROOT)))
                .setNumber(row.get("amount", BigDecimal.class))
                .setContext(Constants.DEFAULT_MONETARY_CONTEXT)
                .create();

        price.setAmount(amount);

        price.setProductReference(row.get("product_reference", String.class));
        price.setProductType(ProductType.valueOf(row.get("product_type", String.class).toUpperCase(Locale.ROOT)));
        price.setCreated(row.get("created", Instant.class));
        price.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        return price;
    };

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    @Override
    public Mono<Price> createPrice(Tenant tenant, Price price) {
        // Les prix sont GLOBAUX : `s_billing.price` n'a pas de colonne `tenant_id`
        // (db.changelog-billing-init.xml), et `CostManager` les apparie par (type, référence) seuls.
        // L'insertion la nommait sans jamais la lier : tout `POST /prices` finissait en 500, masqué
        // tant que la route était commentée (404). Mesuré le 2026-09-28.
        return this.databaseClient
                .sql("""
                        insert into s_billing.price (
                            id,
                            amount,
                            currency,
                            product_reference,
                            product_type,
                            metadata,
                            created
                        ) values (
                            :id,
                            :amount,
                            :currency,
                            :product_reference,
                            :product_type,
                            :metadata,
                            :created
                        )
                        """)
                .bind("id", price.getId())
                .bind("amount", price.getAmount().getNumber().numberValueExact(BigDecimal.class))
                .bind("currency", price.getAmount().getCurrency().getCurrencyCode())
                .bind("created", price.getCreated())
                .bind("product_reference", price.getProductReference())
                // Le pilote R2DBC n'encode pas une enum Java ; le mapper relit en majuscules.
                .bind("product_type", price.getProductType().name())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, price.getMetadata(), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(price)
                .onErrorMap(R2DbcPriceRepositoryAdapterImpl::isDuplicateProduct, e -> duplicateProduct(price));
    }

    /**
     * L'index unique {@code price_product_unique} (changelog {@code billing-updates-0.2-prix-unique}) a
     * refusé l'écriture : deux créations concurrentes du même produit, que le contrôle du gestionnaire
     * n'a pas pu voir. Même 400 que ce contrôle, jamais un 500 (2026-10-06, dette 60).
     */
    static boolean isDuplicateProduct(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof io.r2dbc.spi.R2dbcException r2dbc && "23505".equals(r2dbc.getSqlState())) {
                return true;
            }
            if (t.getMessage() != null && t.getMessage().contains("price_product_unique")) {
                return true;
            }
        }
        return false;
    }

    private static Throwable duplicateProduct(Price price) {
        return StandardErrorCodes.PRICE_INVALID.wrapAsException(price.getId(), "another price already exists for this product");
    }

    /**
     * Les prix sont GLOBAUX (aucune colonne {@code tenant_id}) : le locataire n'entre pas dans la
     * clause. La garde « prix en usage » est rejouée DANS l'instruction : un usage écrit entre le
     * contrôle du gestionnaire et la suppression ne la laisse pas passer (2026-10-06).
     */
    @Override
    public Mono<Void> deletePriceById(Tenant tenant, String priceId) {
        return this.databaseClient
                .sql("delete from s_billing.price p where p.id = :id and not (" + IN_USE + ")")
                .bind("id", priceId)
                .fetch().rowsUpdated()
                // zéro ligne : absent, ou devenu « en usage » entre-temps — le gestionnaire a déjà
                // distingué les deux ; ici, ne rien prétendre avoir supprimé.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.PRICE_NOT_FOUND.getError(priceId)));
    }

    @Override
    public Mono<Price> updatePrice(Tenant tenant, Price price) {
        return this.databaseClient
                .sql("""
                        update s_billing.price set
                        amount = :amount,
                        currency = :currency,
                        product_reference = :product_reference,
                        product_type = :product_type,
                        metadata = :metadata
                        where id = :id
                        """)
                .bind("id", price.getId())
                .bind("amount", price.getAmount().getNumber().numberValueExact(BigDecimal.class))
                .bind("currency", price.getAmount().getCurrency().getCurrencyCode())
                .bind("product_reference", price.getProductReference())
                .bind("product_type", price.getProductType().name())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, price.getMetadata(), new TypeReference<>() {
                }), String.class))
                .fetch().rowsUpdated()
                .flatMap(NothingWrittenException.atLeastOne(price, () -> StandardErrorCodes.PRICE_NOT_FOUND.getError(price.getId())))
                .onErrorMap(R2DbcPriceRepositoryAdapterImpl::isDuplicateProduct, e -> duplicateProduct(price));
    }

    /**
     * Un usage du produit du prix {@code p}, chez un locataire qui a un abonnement non résilié. Le
     * type de produit est comparé sans casse : l'usage l'écrit par {@code toString()}, le prix par
     * {@code name()} — les deux valent le nom de l'énumération aujourd'hui, la comparaison ne parie
     * pas dessus.
     */
    static final String IN_USE = """
            exists (select 1 from s_billing.usage u
                    join s_billing.subscription s on s.tenant_id = u.tenant_id
                    where upper(u.product_type) = upper(p.product_type)
                      and u.product_reference = p.product_reference
                      and (s.status is null or upper(s.status) not in ('CANCELLED', 'CANCELED')))
            """;

    @Override
    public Mono<Boolean> isPriceInUse(Price price) {
        return this.databaseClient
                .sql("select " + IN_USE + " as in_use from (select cast(:product_type as varchar) as product_type, "
                        + "cast(:product_reference as varchar) as product_reference) p")
                .bind("product_type", price.getProductType().name())
                .bind("product_reference", price.getProductReference())
                .map((row, meta) -> Boolean.TRUE.equals(row.get("in_use", Boolean.class)))
                .one()
                .defaultIfEmpty(false);
    }

    @Override
    public Mono<Boolean> existsOtherPriceForProduct(Price price) {
        return this.databaseClient
                .sql("select exists (select 1 from s_billing.price where upper(product_type) = upper(:product_type) "
                        + "and product_reference = :product_reference and id <> :id) as taken")
                .bind("product_type", price.getProductType().name())
                .bind("product_reference", price.getProductReference())
                .bind("id", price.getId())
                .map((row, meta) -> Boolean.TRUE.equals(row.get("taken", Boolean.class)))
                .one()
                .defaultIfEmpty(false);
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Price> findPrices(Tenant tenant) {
        String sql = "select * from s_billing.price";
        return this.databaseClient
                .sql(sql)
                .map(this.priceMapper)
                .all();
    }

    @Override
    public Flux<Price> findAllPrices() {
        String sql = "select * from s_billing.price";
        return this.databaseClient
                .sql(sql)
                .map(this.priceMapper)
                .all();
    }

    @Override
    public Mono<Price> findPriceById(Tenant tenant, String id) {
        return this.databaseClient
                // Même colonne absente qu'à l'insertion : GET /prices/{id} rendait 500 à chaque appel.
                .sql("select * from s_billing.price where id = :id")
                .bind("id", id)
                .map(this.priceMapper)
                .one();
    }
}

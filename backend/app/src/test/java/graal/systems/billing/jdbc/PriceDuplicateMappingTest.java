package graal.systems.billing.jdbc;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.r2dbc.spi.R2dbcDataIntegrityViolationException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The refusal by the {@code price_product_unique} index (two concurrent creations of the same product) comes out
 * as 400 {@code PRICE_INVALID}, like the manager's check, and not as 500 (2026-10-06, debt 60).
 * The real refusal by PostgreSQL is proven by {@code PriceUniquenessMigrationTest}; here, the
 * recognition of the error as R2DBC and Spring wrap it.
 */
class PriceDuplicateMappingTest {

    @Test
    @DisplayName("a uniqueness violation (23505), bare or wrapped by Spring, is recognized; another violation is not")
    void uniqueViolationIsRecognised() {
        R2dbcDataIntegrityViolationException unique = new R2dbcDataIntegrityViolationException(
                "duplicate key value violates unique constraint \"price_product_unique\"", "23505");
        assertThat(R2DbcPriceRepositoryAdapterImpl.isDuplicateProduct(unique)).isTrue();
        assertThat(R2DbcPriceRepositoryAdapterImpl.isDuplicateProduct(new DataIntegrityViolationException("insert", unique))).isTrue();

        R2dbcDataIntegrityViolationException notNull = new R2dbcDataIntegrityViolationException(
                "null value in column \"amount\" of relation \"price\" violates not-null constraint", "23502");
        assertThat(R2DbcPriceRepositoryAdapterImpl.isDuplicateProduct(notNull)).isFalse();
        assertThat(R2DbcPriceRepositoryAdapterImpl.isDuplicateProduct(new IllegalStateException("other"))).isFalse();
    }
}

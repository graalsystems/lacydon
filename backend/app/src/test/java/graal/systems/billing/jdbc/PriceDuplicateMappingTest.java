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
 * Le refus de l'index {@code price_product_unique} (deux créations concurrentes du même produit) sort en
 * 400 {@code PRICE_INVALID}, comme le contrôle du gestionnaire, et pas en 500 (2026-10-06, dette 60).
 * Le refus réel par PostgreSQL est prouvé par {@code PriceUniquenessMigrationTest} ; ici, la
 * reconnaissance de l'erreur telle que R2DBC et Spring l'emballent.
 */
class PriceDuplicateMappingTest {

    @Test
    @DisplayName("une violation d'unicité (23505), nue ou emballée par Spring, est reconnue ; une autre violation ne l'est pas")
    void uniqueViolationIsRecognised() {
        R2dbcDataIntegrityViolationException unique = new R2dbcDataIntegrityViolationException(
                "duplicate key value violates unique constraint \"price_product_unique\"", "23505");
        assertThat(R2DbcPriceRepositoryAdapterImpl.isDuplicateProduct(unique)).isTrue();
        assertThat(R2DbcPriceRepositoryAdapterImpl.isDuplicateProduct(new DataIntegrityViolationException("insert", unique))).isTrue();

        R2dbcDataIntegrityViolationException notNull = new R2dbcDataIntegrityViolationException(
                "null value in column \"amount\" of relation \"price\" violates not-null constraint", "23502");
        assertThat(R2DbcPriceRepositoryAdapterImpl.isDuplicateProduct(notNull)).isFalse();
        assertThat(R2DbcPriceRepositoryAdapterImpl.isDuplicateProduct(new IllegalStateException("autre"))).isFalse();
    }
}

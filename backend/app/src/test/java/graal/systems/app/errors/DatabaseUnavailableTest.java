package graal.systems.app.errors;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SharedErrorCodes;
import io.r2dbc.spi.R2dbcNonTransientResourceException;
import io.r2dbc.spi.R2dbcTimeoutException;
import io.r2dbc.spi.R2dbcTransientResourceException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;

class DatabaseUnavailableTest {

    @Test
    @DisplayName("lock_timeout, pool épuisé : 503 DATABASE_BUSY ; statement_timeout : 504 ; le reste n'est pas reclassé")
    void classifies() {
        var lock = new DataAccessResourceFailureException("wrapped", new R2dbcTransientResourceException("canceling statement due to lock timeout", "55P03"));
        assertThat(DatabaseUnavailable.of(lock)).hasValueSatisfying(v -> {
            assertThat(v.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(v.code()).isEqualTo(SharedErrorCodes.DATABASE_BUSY);
        });
        var pool = new R2dbcTimeoutException("Connection acquisition timed out after 5000ms");
        assertThat(DatabaseUnavailable.of(pool)).hasValueSatisfying(v -> assertThat(v.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        var statement = new R2dbcTimeoutException("canceling statement due to statement timeout", "57014");
        assertThat(DatabaseUnavailable.of(statement)).hasValueSatisfying(v -> {
            assertThat(v.status()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
            assertThat(v.code()).isEqualTo(SharedErrorCodes.DATABASE_TIMEOUT);
        });
        assertThat(DatabaseUnavailable.of(new R2dbcNonTransientResourceException("syntax error", "42601"))).isEmpty();
        assertThat(DatabaseUnavailable.of(new IllegalStateException("x"))).isEmpty();
    }
}

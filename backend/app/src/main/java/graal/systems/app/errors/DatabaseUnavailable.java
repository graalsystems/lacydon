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
import io.r2dbc.spi.R2dbcException;
import io.r2dbc.spi.R2dbcTimeoutException;
import org.springframework.http.HttpStatus;

import java.util.Optional;

/**
 * A database that does not serve in time is not an internal error (2026-10-03): explicit 503 or 504,
 * not a 500 {@code UNKNOWN}. Read from the cause chain (Spring wraps R2DBC exceptions
 * in {@code DataAccessException}):
 * <ul>
 *   <li>{@code lock_timeout} (SQLSTATE {@code 55P03}, {@code lock_not_available}) → 503 {@code
 *       DATABASE_BUSY};</li>
 *   <li>expired connection acquisition ({@code spring.r2dbc.pool.max-acquire-time}; r2dbc-pool throws an
 *       {@code R2dbcTimeoutException} "Connection acquisition timed out", without SQLSTATE) → 503
 *       {@code DATABASE_BUSY};</li>
 *   <li>{@code statement_timeout} (SQLSTATE {@code 57014}, {@code query_canceled}) → 504 {@code
 *       DATABASE_TIMEOUT}.</li>
 * </ul>
 */
public final class DatabaseUnavailable {

    public record Verdict(HttpStatus status, SharedErrorCodes code, String reason) {
    }

    private DatabaseUnavailable() {
    }

    public static Optional<Verdict> of(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof R2dbcException r2dbc) {
                String state = r2dbc.getSqlState();
                if ("55P03".equals(state)) {
                    return Optional.of(new Verdict(HttpStatus.SERVICE_UNAVAILABLE, SharedErrorCodes.DATABASE_BUSY, "lock not available"));
                }
                if ("57014".equals(state)) {
                    return Optional.of(new Verdict(HttpStatus.GATEWAY_TIMEOUT, SharedErrorCodes.DATABASE_TIMEOUT, "statement timeout"));
                }
                if (r2dbc instanceof R2dbcTimeoutException && state == null && String.valueOf(r2dbc.getMessage()).contains("acquisition")) {
                    return Optional.of(new Verdict(HttpStatus.SERVICE_UNAVAILABLE, SharedErrorCodes.DATABASE_BUSY, "no connection available"));
                }
            }
        }
        return Optional.empty();
    }
}

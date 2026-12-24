package graal.systems.app.errors;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A mandatory field missing from the body, recognized by the error it causes on write (2026-10-05): without
 * this, it came out as 500 {@code UNKNOWN} (NoServerErrorOnWritesTest: secrets, payment methods, firewall
 * rules, catalog, infrastructures…). Two forms, searched for in the whole cause chain:
 * <ul>
 *   <li>R2DBC: {@code Value for parameter <x> must not be null. Use bindNull(...) instead.} — a {@code bind}
 *       on a missing value;</li>
 *   <li>PostgreSQL: {@code null value in column "<x>" ... violates not-null constraint} (SQLSTATE 23502).</li>
 * </ul>
 * The name returned is that of the column or parameter, in {@code snake_case} like the contract. It is a SAFETY
 * NET: it does not undo a side effect already produced before the write (a call to Keycloak, to S3); a value
 * that the domain should have computed, and not the caller supplied, would be wrongly attributed — hence the
 * WARN with the cause.
 */
final class MissingField {

    private static final Pattern BIND = Pattern.compile("Value for parameter (\\w+) must not be null");
    private static final Pattern NOT_NULL = Pattern.compile("null value in column \"(\\w+)\"");

    private MissingField() {
    }

    static Optional<String> of(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            String message = t.getMessage();
            if (message == null) {
                continue;
            }
            Matcher bind = BIND.matcher(message);
            if (bind.find()) {
                return Optional.of(bind.group(1));
            }
            Matcher notNull = NOT_NULL.matcher(message);
            if (notNull.find()) {
                return Optional.of(notNull.group(1));
            }
        }
        return Optional.empty();
    }
}

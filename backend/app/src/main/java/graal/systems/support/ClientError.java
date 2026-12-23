package graal.systems.support;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/**
 * A console error reported by {@code POST /client-errors} (2026-10-19): what React Query's error
 * boundary and global {@code onError} handlers saw, and nothing else. The fields are those of the
 * body as received (strings, {@code null} if absent); the domain validates them, truncates them and removes
 * any query string before logging them.
 *
 * <p><strong>Never any data typed by the user</strong>: the console sends no form value,
 * no request body and no full URL — the route is a path, without {@code ?} or {@code #}.</p>
 *
 * @param kind      what raised the error, bounded ({@link Kind})
 * @param message   the error message
 * @param stack     the JavaScript stack, optional
 * @param route     the console path ({@code /energie-demo/jobs}), optional
 * @param userAgent the browser's user agent, optional
 * @param traceId   the API correlation reference ({@code X-Request-Id}) when the error comes from it
 * @param release   the version of the console that saw it
 */
public record ClientError(String kind, String message, String stack, String route, String userAgent,
                          String traceId, String release) {

    /** The field names accepted in the body, and only those. */
    public static final java.util.List<String> FIELDS =
            java.util.List.of("kind", "message", "stack", "route", "userAgent", "traceId", "release");

    /**
     * What raised the error on the console side. Bounded: it is also the {@code kind} label of the
     * {@code graal.client.errors} counter, whose cardinality must not depend on the caller.
     */
    public enum Kind {
        /** error boundary: a render or a route load threw */
        RENDER,
        /** {@code QueryCache.onError}: a read failed */
        QUERY,
        /** {@code MutationCache.onError}: a write failed */
        MUTATION,
        /** other source */
        OTHER;

        public String wire() {
            return name().toLowerCase(Locale.ROOT);
        }

        public static Optional<Kind> fromWire(String value) {
            return Arrays.stream(values()).filter(k -> k.wire().equals(value)).findFirst();
        }
    }
}

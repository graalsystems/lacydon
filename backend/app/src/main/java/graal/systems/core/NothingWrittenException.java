package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Mono;

import java.util.function.Function;
import java.util.function.Supplier;

/**
 * A write that touched no row — debt 29 of {@code backend/CLAUDE.md}.
 *
 * <p>The domain re-reads the resource (the {@code find}) then writes ({@code update}/{@code delete}). Between
 * the two, the row may have disappeared (concurrent deletion), or the {@code where} of the write
 * be narrower than that of the {@code find} (tenant, global row…). Before, the adapter chained
 * {@code .then()} and the API answered 200/202 for an operation that had not taken place.</p>
 *
 * <p>Now the adapter COUNTS the rows ({@code rowsUpdated()}) and, on zero, throws this
 * exception with the {@code *_NOT_FOUND} error ALREADY returned by the resource handler when the
 * {@code find} is empty. {@code RefusalStatus} turns it into <strong>404</strong>: exactly the response
 * the caller would have got had the row disappeared a millisecond earlier. No new code, no
 * new status.</p>
 */
public class NothingWrittenException extends InternalException {

    public NothingWrittenException(Error error) {
        super(error);
    }

    /**
     * To be plugged behind {@code .fetch().rowsUpdated()} of a write that designates ONE resource:
     * empty if at least one row was written, otherwise {@link NothingWrittenException} with {@code absent}.
     */
    public static Function<Long, Mono<Void>> atLeastOne(Supplier<Error> absent) {
        return rows -> rows != null && rows > 0
                ? Mono.<Void>empty()
                : Mono.<Void>error(new NothingWrittenException(absent.get()));
    }

    /** Variant for an update returning the written object: {@code written} if at least one row, otherwise the error. */
    public static <T> Function<Long, Mono<T>> atLeastOne(T written, Supplier<Error> absent) {
        return rows -> rows != null && rows > 0
                ? Mono.just(written)
                : Mono.<T>error(new NothingWrittenException(absent.get()));
    }
}

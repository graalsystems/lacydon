// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.blob;

import graal.systems.system.StandardErrorCodes;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/** The pages of a paged storage listing, one after the other, within a time budget. */
public final class ListingPages {

    private ListingPages() {
    }

    /**
     * {@code page} of {@code null} then of each token {@code next} gives, a page being asked only when the previous one
     * was consumed. {@code budget} is the time the storage has to answer, all pages together: only the requests to the
     * storage count, and only they are cancelled, never what the caller does with a page.
     */
    public static <P> Flux<P> follow(Function<String, Mono<P>> page, Function<P, String> next, Duration budget) {
        return Flux.defer(() -> {
            AtomicLong left = new AtomicLong(budget.toNanos());
            Function<String, Mono<P>> timed = token -> Mono.defer(() -> {
                long asked = System.nanoTime();
                return page.apply(token)
                        .timeout(Duration.ofNanos(Math.max(0, left.get())))
                        .onErrorMap(TimeoutException.class, e -> StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException(
                                "the listing was not answered within " + budget.toSeconds() + " seconds"))
                        .doOnNext(answered -> left.addAndGet(asked - System.nanoTime()));
            });
            return timed.apply(null).expand(answered -> {
                String token = next.apply(answered);
                return token == null ? Mono.empty() : timed.apply(token);
            });
        });
    }
}

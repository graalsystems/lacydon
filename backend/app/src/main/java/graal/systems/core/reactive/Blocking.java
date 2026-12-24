package graal.systems.core.reactive;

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

import java.util.Collection;
import java.util.concurrent.Callable;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * A <strong>blocking</strong> call (Feign, Kubernetes client, Keycloak admin, S3) returned to a
 * reactive chain, on a thread that is allowed to block.
 *
 * <h2>Why this type exists, and what not having it cost</h2>
 *
 * <p>{@code Mono.fromCallable(…)} runs its {@link Callable} <strong>on the thread that
 * subscribes</strong>. In a WebFlux application, that thread is an event loop: either
 * {@code reactor-http-nio-*} (the server) or {@code reactor-tcp-nio-*} (the R2DBC connection, as soon
 * as the chain comes from a SQL query). Blocking there does not slow down one call: it stops
 * <strong>everything that loop serves</strong>.</p>
 *
 * <p>And graal is a <strong>monolith</strong> whose {@code Remote*} adapters talked to
 * {@code localhost} until workstream C6: their Feign calls were <strong>self-calls</strong>.
 * Blocking the loop therefore amounted to preventing the process from serving the request it was itself
 * waiting for. Measured on 2026-09-27, under the load of the live Playwright suite:</p>
 *
 * <pre>
 * feign.RetryableException: Read timed out executing
 *     GET http://localhost:8080/api/v1/remote/users/00000000-0000-4000-8000-000000000001
 *   on thread [reactor-tcp-nio-15]
 * </pre>
 *
 * <p>The same request, sent from outside at the same moment: <strong>200 in 70 ms</strong>. The
 * defect is therefore only visible under concurrency, and it shows up as an empty screen — the console
 * rendered its {@code <h1>} and nothing below, without an error message. Four checks of the live
 * suite fell on it, including the login of act 2.</p>
 *
 * <h2>What this type is not</h2>
 *
 * <p>It is <strong>not</strong> a permission to block. It is a localized admission: as long as a
 * client is blocking (Kubernetes, Keycloak admin, S3), the call must go to
 * {@link Schedulers#boundedElastic()}. For the API's calls to itself, the real fix —
 * a direct in-process call — has been in place since C6: the bridges of {@code graal.systems.app.bridge}
 * call reactive ports and have nothing left to offload.</p>
 *
 * @see <a href="https://projectreactor.io/docs/core/release/reference/#faq.wrap-blocking">Reactor,
 *      "How do I wrap a synchronous, blocking call?"</a>
 */
public final class Blocking {

    private Blocking() {
    }

    /**
     * The {@code Mono} of a blocking call, subscribed on {@link Schedulers#boundedElastic()}.
     *
     * <p>Replaces {@code Mono.fromCallable(…)} wherever the body blocks. The
     * {@code subscribeOn} applies to <strong>the whole chain upstream</strong> of the subscription point,
     * so it is correct to apply it here and chain {@code .map(…)} afterwards.</p>
     */
    public static <T> Mono<T> call(Callable<? extends T> blockingCall) {
        return Mono.<T>fromCallable(blockingCall).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * The {@code Flux} of the elements of a blocking call that returns a collection.
     *
     * <p>Preferable to a hand-written {@code Blocking.call(…).flatMapMany(Flux::fromIterable)}, and
     * not only for concision: an empty Feign body returns {@code null},
     * {@code Flux.fromIterable(null)} then throws a {@code NullPointerException}, whereas here
     * {@code Mono.fromCallable} of a {@code null} gives an <strong>empty</strong> {@code Mono} and
     * {@code flatMapIterable} is never called — the flux is empty, which is the right
     * answer.</p>
     */
    public static <T> Flux<T> callMany(Callable<? extends Collection<T>> blockingCall) {
        return Blocking.<Collection<T>>call(blockingCall).flatMapIterable(collection -> collection);
    }
}

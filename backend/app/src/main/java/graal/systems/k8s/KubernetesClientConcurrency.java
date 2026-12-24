package graal.systems.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.WebSocketClientOptions;
import io.vertx.ext.web.client.WebClientOptions;

/**
 * Concurrency limit on calls to the apiserver, set explicitly.
 *
 * <h2>Why this class exists</h2>
 * <p>The apiserver is <strong>shared between all the tenants of the cluster</strong> and "bounded
 * concurrency" is a guardrail of the paved road. Before the upgrade, the okhttp factory set an
 * {@code okhttp3.Dispatcher} at <strong>32 requests in flight</strong>. fabric8 8.0.0 moved to
 * {@code kubernetes-httpclient-vertx-5}, whose {@code Vertx5HttpClientBuilder} explicitly sets
 * <strong>8192</strong> — read in the bytecode: {@code PoolOptions.setHttp1MaxSize(8192)},
 * {@code setHttp2MaxSize(8192)} and {@code WebSocketClientOptions.setMaxConnections(8192)}.</p>
 *
 * <h2>What is bounded, and how</h2>
 * <p>okhttp bounded <em>requests in flight</em>, vert.x bounds <em>pool connections</em>:
 * the equivalence is not automatic. In HTTP/1.1 it holds (one request per connection at a
 * time). In HTTP/2 it does not: each connection multiplexes several streams, and
 * {@code HttpClientOptions.getHttp2MultiplexingLimit()} is {@code -1} by default, that is,
 * "as many streams as the server announces" ({@code SETTINGS_MAX_CONCURRENT_STREAMS}, often
 * 250 on the apiserver side). A cap set only on {@code http2MaxSize} therefore bounds NOTHING in
 * HTTP/2.</p>
 * <p>The limit is therefore expressed as <strong>concurrent requests per endpoint</strong>,
 * and translated into both protocols:</p>
 * <ul>
 *   <li>HTTP/1.1: {@code http1MaxSize = N} connections, one request each → N in flight;</li>
 *   <li>HTTP/2: {@code http2MaxSize = 1} connection and {@code http2MultiplexingLimit = N} streams
 *       → N in flight, with the normal shape of HTTP/2 (one multiplexed connection).</li>
 * </ul>
 * <p><em>Watches</em> go through the WebSocket client, which has its own cap: it is bounded
 * separately, because a watch is a long connection and not a request in flight.</p>
 *
 * <h2>What does not work, and must not be tried again</h2>
 * <p>{@code Config.maxConcurrentRequests} and {@code Config.maxConcurrentRequestsPerHost} are
 * inert: checked jar by jar, in 6.8.0 as in 8.0.0, these two fields only appear in
 * {@code Config}/{@code SundrioConfig} and their builders — no HTTP implementation reads them.
 * That is already why the original code went through a factory.</p>
 */
public final class KubernetesClientConcurrency {

    /**
     * Default value of {@code graal.kubernetes.client.max-concurrent-requests-per-endpoint}:
     * carries over the 32 requests in flight of the pre-upgrade okhttp factory.
     */
    public static final int DEFAULT_MAX_CONCURRENT_REQUESTS_PER_ENDPOINT = 32;

    /**
     * Default value of {@code graal.kubernetes.client.max-watch-connections-per-endpoint}.
     * A single {@code graal-api} replica carries the watcher: 32 concurrent watches per
     * apiserver is plenty, and above all bounded (the fabric8 default is 8192).
     */
    public static final int DEFAULT_MAX_WATCH_CONNECTIONS_PER_ENDPOINT = 32;

    private KubernetesClientConcurrency() {
    }

    /**
     * Applies the limit to the options of the vert.x client built by fabric8.
     *
     * @param webClientOptions       HTTP options (inherits from {@code HttpClientOptions})
     * @param webSocketClientOptions options of the WebSocket client, used by watches
     * @param poolOptions            options of the connection pool
     * @param maxConcurrentRequests  concurrent requests allowed per endpoint
     * @param maxWatchConnections    concurrent WebSocket connections per endpoint
     */
    public static void apply(WebClientOptions webClientOptions,
                             WebSocketClientOptions webSocketClientOptions,
                             PoolOptions poolOptions,
                             int maxConcurrentRequests,
                             int maxWatchConnections) {
        if (maxConcurrentRequests < 1) {
            throw new IllegalArgumentException(
                    "graal.kubernetes.client.max-concurrent-requests-per-endpoint must be at least 1, got "
                            + maxConcurrentRequests);
        }
        if (maxWatchConnections < 1) {
            throw new IllegalArgumentException(
                    "graal.kubernetes.client.max-watch-connections-per-endpoint must be at least 1, got "
                            + maxWatchConnections);
        }

        // HTTP/1.1: one request per connection at a time.
        poolOptions.setHttp1MaxSize(maxConcurrentRequests);

        // HTTP/2: one connection, N streams. The two settings go together — bounding only
        // http2MaxSize would let the server decide the number of streams.
        poolOptions.setHttp2MaxSize(1);
        webClientOptions.setHttp2MultiplexingLimit(maxConcurrentRequests);

        // Watches.
        webSocketClientOptions.setMaxConnections(maxWatchConnections);
    }
}

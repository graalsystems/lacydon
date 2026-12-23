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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Locks down the concurrency limit toward the apiserver.
 *
 * <p>This test starts from the values fabric8 actually sets — {@code Vertx5HttpClientBuilder} sets
 * 8192 on {@code http1MaxSize}, {@code http2MaxSize} and {@code WebSocketClientOptions.maxConnections}
 * — then checks that after {@code apply(...)} the effective concurrency is indeed bounded, in both
 * protocols.</p>
 */
class KubernetesClientConcurrencyTests {

    /** What fabric8 8.0.0 sets before {@code additionalConfig} is called. */
    private static final int FABRIC8_DEFAULT = 8192;

    @Test
    @DisplayName("HTTP/1.1: the bound is the number of connections in the pool")
    void http1_is_bounded_by_the_pool() {
        PoolOptions pool = new PoolOptions().setHttp1MaxSize(FABRIC8_DEFAULT).setHttp2MaxSize(FABRIC8_DEFAULT);

        KubernetesClientConcurrency.apply(new WebClientOptions(), new WebSocketClientOptions(), pool, 32, 32);

        assertThat(pool.getHttp1MaxSize()).isEqualTo(32);
    }

    @Test
    @DisplayName("HTTP/2: bounding the pool is not enough, multiplexing must be bounded too")
    void http2_is_bounded_by_multiplexing() {
        PoolOptions pool = new PoolOptions().setHttp1MaxSize(FABRIC8_DEFAULT).setHttp2MaxSize(FABRIC8_DEFAULT);
        WebClientOptions http = new WebClientOptions();

        // vert.x's default: -1, that is "as many streams as the server announces".
        // That is precisely what makes a cap set on http2MaxSize alone have no effect.
        assertThat(http.getHttp2MultiplexingLimit()).isEqualTo(-1);

        KubernetesClientConcurrency.apply(http, new WebSocketClientOptions(), pool, 32, 32);

        assertThat(pool.getHttp2MaxSize()).isEqualTo(1);
        assertThat(http.getHttp2MultiplexingLimit()).isEqualTo(32);
        // Requests in flight = connections x streams per connection.
        assertThat(pool.getHttp2MaxSize() * http.getHttp2MultiplexingLimit()).isEqualTo(32);
    }

    @Test
    @DisplayName("Watches (WebSocket) have their own ceiling, also lowered")
    void watches_are_bounded() {
        WebSocketClientOptions ws = new WebSocketClientOptions().setMaxConnections(FABRIC8_DEFAULT);

        KubernetesClientConcurrency.apply(new WebClientOptions(), ws, new PoolOptions(), 32, 8);

        assertThat(ws.getMaxConnections()).isEqualTo(8);
    }

    @Test
    @DisplayName("The default values reproduce the 32 in-flight requests of the okhttp factory")
    void the_defaults_follow_okhttp() {
        assertThat(KubernetesClientConcurrency.DEFAULT_MAX_CONCURRENT_REQUESTS_PER_ENDPOINT).isEqualTo(32);
        assertThat(KubernetesClientConcurrency.DEFAULT_MAX_WATCH_CONNECTIONS_PER_ENDPOINT).isEqualTo(32);
    }

    @Test
    @DisplayName("An absurd bound is refused at startup, not silently ignored")
    void an_absurd_bound_is_refused() {
        assertThatThrownBy(() -> KubernetesClientConcurrency.apply(
                new WebClientOptions(), new WebSocketClientOptions(), new PoolOptions(), 0, 32))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-concurrent-requests-per-endpoint");

        assertThatThrownBy(() -> KubernetesClientConcurrency.apply(
                new WebClientOptions(), new WebSocketClientOptions(), new PoolOptions(), 32, -1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-watch-connections-per-endpoint");
    }
}

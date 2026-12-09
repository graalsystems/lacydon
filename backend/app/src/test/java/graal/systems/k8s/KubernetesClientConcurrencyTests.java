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
 * Verrouille la borne de concurrence vers l'apiserver.
 *
 * <p>Ce test part des valeurs que fabric8 pose réellement — {@code Vertx5HttpClientBuilder} fixe
 * 8192 sur {@code http1MaxSize}, {@code http2MaxSize} et {@code WebSocketClientOptions.maxConnections}
 * — puis vérifie qu'après {@code apply(...)} la concurrence effective est bien bornée, dans les
 * deux protocoles.</p>
 */
class KubernetesClientConcurrencyTests {

    /** Ce que fabric8 8.0.0 pose avant que {@code additionalConfig} ne soit appelé. */
    private static final int DEFAUT_FABRIC8 = 8192;

    @Test
    @DisplayName("HTTP/1.1 : la borne est le nombre de connexions du pool")
    void http1_est_borne_par_le_pool() {
        PoolOptions pool = new PoolOptions().setHttp1MaxSize(DEFAUT_FABRIC8).setHttp2MaxSize(DEFAUT_FABRIC8);

        KubernetesClientConcurrency.apply(new WebClientOptions(), new WebSocketClientOptions(), pool, 32, 32);

        assertThat(pool.getHttp1MaxSize()).isEqualTo(32);
    }

    @Test
    @DisplayName("HTTP/2 : borner le pool ne suffit pas, il faut aussi le multiplexage")
    void http2_est_borne_par_le_multiplexage() {
        PoolOptions pool = new PoolOptions().setHttp1MaxSize(DEFAUT_FABRIC8).setHttp2MaxSize(DEFAUT_FABRIC8);
        WebClientOptions http = new WebClientOptions();

        // Le défaut de vert.x : -1, c'est-à-dire « autant de flux que le serveur en annonce ».
        // C'est précisément ce qui rend un plafond posé sur http2MaxSize seul sans effet.
        assertThat(http.getHttp2MultiplexingLimit()).isEqualTo(-1);

        KubernetesClientConcurrency.apply(http, new WebSocketClientOptions(), pool, 32, 32);

        assertThat(pool.getHttp2MaxSize()).isEqualTo(1);
        assertThat(http.getHttp2MultiplexingLimit()).isEqualTo(32);
        // Requêtes en vol = connexions x flux par connexion.
        assertThat(pool.getHttp2MaxSize() * http.getHttp2MultiplexingLimit()).isEqualTo(32);
    }

    @Test
    @DisplayName("Les watches (WebSocket) ont leur propre plafond, lui aussi abaissé")
    void les_watches_sont_bornees() {
        WebSocketClientOptions ws = new WebSocketClientOptions().setMaxConnections(DEFAUT_FABRIC8);

        KubernetesClientConcurrency.apply(new WebClientOptions(), ws, new PoolOptions(), 32, 8);

        assertThat(ws.getMaxConnections()).isEqualTo(8);
    }

    @Test
    @DisplayName("Les valeurs par défaut reprennent les 32 requêtes en vol de la fabrique okhttp")
    void les_defauts_reprennent_okhttp() {
        assertThat(KubernetesClientConcurrency.DEFAULT_MAX_CONCURRENT_REQUESTS_PER_ENDPOINT).isEqualTo(32);
        assertThat(KubernetesClientConcurrency.DEFAULT_MAX_WATCH_CONNECTIONS_PER_ENDPOINT).isEqualTo(32);
    }

    @Test
    @DisplayName("Une borne absurde est refusée au démarrage, pas silencieusement ignorée")
    void une_borne_absurde_est_refusee() {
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

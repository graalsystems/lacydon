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
 * Borne de concurrence des appels vers l'apiserver, posée explicitement.
 *
 * <h2>Pourquoi cette classe existe</h2>
 * <p>L'apiserver est <strong>partagé entre tous les locataires du cluster</strong> et « concurrence
 * bornée » est un garde-fou du paved road. Avant la montée, la fabrique okhttp posait un
 * {@code okhttp3.Dispatcher} à <strong>32 requêtes en vol</strong>. fabric8 8.0.0 est passé à
 * {@code kubernetes-httpclient-vertx-5}, dont {@code Vertx5HttpClientBuilder} fixe explicitement
 * <strong>8192</strong> — lu dans le bytecode : {@code PoolOptions.setHttp1MaxSize(8192)},
 * {@code setHttp2MaxSize(8192)} et {@code WebSocketClientOptions.setMaxConnections(8192)}.</p>
 *
 * <h2>Ce qui est borné, et comment</h2>
 * <p>okhttp bornait les <em>requêtes en vol</em>, vert.x borne les <em>connexions du pool</em> :
 * l'équivalence n'est pas automatique. En HTTP/1.1 elle l'est (une requête par connexion à la
 * fois). En HTTP/2 non : chaque connexion multiplexe plusieurs flux, et
 * {@code HttpClientOptions.getHttp2MultiplexingLimit()} vaut {@code -1} par défaut, c'est-à-dire
 * « autant de flux que le serveur en annonce » ({@code SETTINGS_MAX_CONCURRENT_STREAMS}, souvent
 * 250 côté apiserver). Un plafond posé uniquement sur {@code http2MaxSize} ne borne donc RIEN en
 * HTTP/2.</p>
 * <p>La borne est donc exprimée en <strong>requêtes simultanées par point de terminaison</strong>,
 * et traduite dans les deux protocoles :</p>
 * <ul>
 *   <li>HTTP/1.1 : {@code http1MaxSize = N} connexions, une requête chacune → N en vol ;</li>
 *   <li>HTTP/2 : {@code http2MaxSize = 1} connexion et {@code http2MultiplexingLimit = N} flux
 *       → N en vol, avec la forme normale de HTTP/2 (une connexion multiplexée).</li>
 * </ul>
 * <p>Les <em>watches</em> passent par le client WebSocket, qui a son propre plafond : il est borné
 * séparément, parce qu'une watch est une connexion longue et non une requête en vol.</p>
 *
 * <h2>Ce qui ne marche pas, et qu'il ne faut pas réessayer</h2>
 * <p>{@code Config.maxConcurrentRequests} et {@code Config.maxConcurrentRequestsPerHost} sont
 * inertes : vérifié jar par jar, en 6.8.0 comme en 8.0.0, ces deux champs n'apparaissent que dans
 * {@code Config}/{@code SundrioConfig} et leurs builders — aucune implémentation HTTP ne les lit.
 * C'est déjà pour cela que le code d'origine passait par une fabrique.</p>
 */
public final class KubernetesClientConcurrency {

    /**
     * Valeur par défaut de {@code graal.kubernetes.client.max-concurrent-requests-per-endpoint} :
     * reprend les 32 requêtes en vol de la fabrique okhttp d'avant la montée.
     */
    public static final int DEFAULT_MAX_CONCURRENT_REQUESTS_PER_ENDPOINT = 32;

    /**
     * Valeur par défaut de {@code graal.kubernetes.client.max-watch-connections-per-endpoint}.
     * Une seule réplique de {@code graal-api} porte le watcher : 32 watches simultanées par
     * apiserver est large, et surtout borné (le défaut de fabric8 est 8192).
     */
    public static final int DEFAULT_MAX_WATCH_CONNECTIONS_PER_ENDPOINT = 32;

    private KubernetesClientConcurrency() {
    }

    /**
     * Applique la borne aux options du client vert.x construit par fabric8.
     *
     * @param webClientOptions       options HTTP (hérite de {@code HttpClientOptions})
     * @param webSocketClientOptions options du client WebSocket, utilisé par les watches
     * @param poolOptions            options du pool de connexions
     * @param maxConcurrentRequests  requêtes simultanées autorisées par point de terminaison
     * @param maxWatchConnections    connexions WebSocket simultanées par point de terminaison
     */
    public static void apply(WebClientOptions webClientOptions,
                             WebSocketClientOptions webSocketClientOptions,
                             PoolOptions poolOptions,
                             int maxConcurrentRequests,
                             int maxWatchConnections) {
        if (maxConcurrentRequests < 1) {
            throw new IllegalArgumentException(
                    "graal.kubernetes.client.max-concurrent-requests-per-endpoint doit valoir au moins 1, reçu "
                            + maxConcurrentRequests);
        }
        if (maxWatchConnections < 1) {
            throw new IllegalArgumentException(
                    "graal.kubernetes.client.max-watch-connections-per-endpoint doit valoir au moins 1, reçu "
                            + maxWatchConnections);
        }

        // HTTP/1.1 : une requête par connexion à la fois.
        poolOptions.setHttp1MaxSize(maxConcurrentRequests);

        // HTTP/2 : une connexion, N flux. Les deux réglages vont ensemble — borner seulement
        // http2MaxSize laisserait le serveur décider du nombre de flux.
        poolOptions.setHttp2MaxSize(1);
        webClientOptions.setHttp2MultiplexingLimit(maxConcurrentRequests);

        // Watches.
        webSocketClientOptions.setMaxConnections(maxWatchConnections);
    }
}

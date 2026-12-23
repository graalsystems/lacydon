package graal.systems.k8s;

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

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.RemovalCause;
import com.google.common.cache.RemovalListener;
import graal.systems.core.KubeconfigPolicy;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.reactive.Blocking;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.fabric8.kubernetes.client.vertx5.Vertx5HttpClientFactory;
import io.micrometer.core.instrument.MeterRegistry;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.WebSocketClientOptions;
import io.vertx.ext.web.client.WebClientOptions;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.bouncycastle.util.io.pem.PemReader;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class DefaultKubernetesClientFactory implements KubernetesClientFactory {

    /** {@link KubernetesTarget#getMode()} mode: the pod's ServiceAccount (S6). */
    public static final String IN_CLUSTER = "in-cluster";
    public static final String SERVICE_ACCOUNT_DIR = "/var/run/secrets/kubernetes.io/serviceaccount";
    /** Override of the ServiceAccount directory, for tests. */
    public static final String SERVICE_ACCOUNT_DIR_PROPERTY = "graal.kubernetes.serviceaccount-dir";

    public static final int CLIENT_BUILD_TIMEOUT = 2000;
    public static final int CONNECTION_TIMEOUT = 2000;
    public static final int REQUEST_TIMEOUT = 2000;
    public static final int CALL_TIMEOUT = 2000;

    /**
     * Concurrent requests allowed to an apiserver. Explicit and CONFIGURABLE limit: it is set
     * by {@code graal.kubernetes.client.max-concurrent-requests-per-endpoint}, default 32,
     * the value that the former okhttp factory imposed via its {@code Dispatcher}. Exact
     * translation in both protocols: see {@link KubernetesClientConcurrency}.
     */
    @Value("${graal.kubernetes.client.max-concurrent-requests-per-endpoint:"
            + KubernetesClientConcurrency.DEFAULT_MAX_CONCURRENT_REQUESTS_PER_ENDPOINT + "}")
    private int maxConcurrentRequestsPerEndpoint = KubernetesClientConcurrency.DEFAULT_MAX_CONCURRENT_REQUESTS_PER_ENDPOINT;

    /**
     * Concurrent WebSocket connections (the watches) to an apiserver. Set by
     * {@code graal.kubernetes.client.max-watch-connections-per-endpoint}, default 32.
     */
    @Value("${graal.kubernetes.client.max-watch-connections-per-endpoint:"
            + KubernetesClientConcurrency.DEFAULT_MAX_WATCH_CONNECTIONS_PER_ENDPOINT + "}")
    private int maxWatchConnectionsPerEndpoint = KubernetesClientConcurrency.DEFAULT_MAX_WATCH_CONNECTIONS_PER_ENDPOINT;

    /**
     * {@code graal.k8s.api.requests}: an interceptor set on every client built here. By setter
     * and optional: tests build this factory with no argument, and record nothing.
     */
    private KubernetesApiMetrics apiMetrics = new KubernetesApiMetrics(null);

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.apiMetrics = new KubernetesApiMetrics(meterRegistry);
    }

    /**
     * The address policy replayed for an UNTRUSTED target (2026-10-24). By setter and optional:
     * tests build this factory with no argument (no allow list, real DNS).
     */
    private KubeconfigServerPolicy kubeconfigServerPolicy = KubeconfigServerPolicy.closed();

    @Autowired(required = false)
    public void setKubeconfigServerPolicy(KubeconfigServerPolicy kubeconfigServerPolicy) {
        this.kubeconfigServerPolicy = kubeconfigServerPolicy;
    }

    /** The own Vert.x of a pinned-address client, closed with it. */
    private final java.util.Map<KubernetesClient, io.vertx.core.Vertx> pinnedVertx = new java.util.concurrent.ConcurrentHashMap<>();

    void close(KubernetesClient client) {
        client.close();
        io.vertx.core.Vertx vertx = this.pinnedVertx.remove(client);
        if (vertx != null) {
            vertx.close();
        }
    }

    final Cache<KubernetesTarget, KubernetesClient> cache = CacheBuilder.newBuilder()
//            .expireAfterAccess(Duration.ofMinutes(60)) // No expiration
            .concurrencyLevel(1) // Need only one Kubernetes client per target, it carries the concurrency bound
            .removalListener((RemovalListener<KubernetesTarget, KubernetesClient>) notification -> {
                KubernetesClient removed = notification.getValue();
                if (removed == null) {
                    return;
                }
                RemovalCause cause = notification.getCause();
                if (cause == RemovalCause.REPLACED || cause == RemovalCause.EXPLICIT) {
                    // Should no longer happen (atomic creation, adopt): we close the old client and its Vert.x.
                    log.warn("Kubernetes client replaced in the cache ({}): the old client is closed", cause.name());
                } else {
                    log.debug("Closing client due to {}", cause.name());
                }
                close(removed);
            })
            .build();

    /**
     * Counter-review (E): the clients of UNTRUSTED targets (tenant clusters, one Vert.x each) do not
     * live forever — bounded in number and closed after one hour without use, client AND Vert.x. A watch in
     * progress on a closed client reopens with a new client (RunEventWatcher loop), which replays the policy.
     */
    final Cache<KubernetesTarget, KubernetesClient> untrustedCache = CacheBuilder.newBuilder()
            .maximumSize(UNTRUSTED_CLIENTS_MAX)
            .expireAfterAccess(Duration.ofHours(1))
            .removalListener((RemovalListener<KubernetesTarget, KubernetesClient>) notification -> {
                if (notification.getValue() != null) {
                    log.debug("Closing the client of an untrusted target ({})", notification.getCause().name());
                    close(notification.getValue());
                }
            })
            .build();

    /** Untrusted-target clients kept at one time. */
    static final int UNTRUSTED_CLIENTS_MAX = 256;

    private Cache<KubernetesTarget, KubernetesClient> cacheFor(KubernetesTarget target) {
        return target.isUntrusted() ? this.untrustedCache : this.cache;
    }

    // https://docs.cloudbees.com/docs/cloudbees-ci-kb/latest/client-and-managed-controllers/considerations-for-kubernetes-clients-connection-when-using-kubernetes-plugin

    @SneakyThrows
    public static String inlineCaCert(String cacert) {
        StringReader reader = new StringReader(cacert);
        PemReader pr = new PemReader(reader);
        return Base64.getEncoder().encodeToString(pr.readPemObject().getContent());
    }

    @Override
    public <T> Mono<T> usingKubeClientWhen(KubernetesTarget target, Function<KubernetesClient, Mono<T>> toExecute) {
        return Mono.usingWhen(
                getKubernetesClientFromCache(target),
                client -> toExecute.apply(client),
                client -> Mono.fromCallable(() -> 1));
    }

    @Override
    public <T> Mono<T> usingKubeClient(KubernetesTarget target, Function<KubernetesClient, T> toExecute) {
        return Mono.usingWhen(
                getKubernetesClientFromCache(target),
                client -> Mono.just(toExecute.apply(client)),
                client -> Blocking.call(() -> 1));
    }

    @Override
    public Mono<KubernetesClient> getKubernetesClientFromCache(KubernetesTarget target) {
        if (target == null) {
            // An infrastructure with no target (kubeconfig, mode): explicit 400, no longer a cache NPE (500), 2026-10-05.
            return Mono.error(graal.systems.core.SharedErrorCodes.INFRASTRUCTURE_CONFIGURATION_ERROR.wrapAsException("no Kubernetes target"));
        }
        Cache<KubernetesTarget, KubernetesClient> clients = cacheFor(target);
        return Mono.defer(() -> {
            KubernetesClient cached = clients.getIfPresent(target);
            if (cached != null) {
                return Mono.just(cached);
            }
            // Atomic creation: concurrent calls for the same target share ONE construction.
            return this.inflight.computeIfAbsent(target, t -> Mono.defer(() -> {
                        KubernetesClient again = clients.getIfPresent(t);
                        return again != null ? Mono.just(again)
                                : this.buildKubernetesClient(t).map(built -> adopt(clients, t, built));
                    })
                    .doFinally(signal -> this.inflight.remove(t))
                    .cache());
        });
    }

    /** Constructions in progress, one per target. */
    private final java.util.concurrent.ConcurrentMap<KubernetesTarget, Mono<KubernetesClient>> inflight = new java.util.concurrent.ConcurrentHashMap<>();

    /** Keeps {@code built} if it is the first; otherwise closes it (client + Vert.x) and returns the cached one. */
    private KubernetesClient adopt(Cache<KubernetesTarget, KubernetesClient> clients, KubernetesTarget target, KubernetesClient built) {
        KubernetesClient previous = clients.asMap().putIfAbsent(target, built);
        if (previous == null) {
            return built;
        }
        log.warn("Two Kubernetes clients built for the same target: the second one is closed");
        close(built);
        return previous;
    }

    /**
     * A NEW client, outside the cache, closed after use: the check of a target that may not be
     * registered yet (creation, PATCH, {@code POST /infrastructures/{id}/check}) must not
     * leave an eternal client per attempt in the cache. A construction error (refused kubeconfig,
     * in-cluster mode outside a pod…) goes out as an error of the {@link Mono}, never as a thrown exception.
     */
    @Override
    public <T> Mono<T> usingFreshKubeClient(KubernetesTarget target, Function<KubernetesClient, T> toExecute) {
        if (target == null) {
            return Mono.error(graal.systems.core.SharedErrorCodes.INFRASTRUCTURE_CONFIGURATION_ERROR.wrapAsException("no Kubernetes target"));
        }
        return Mono.usingWhen(
                Mono.defer(() -> buildKubernetesClient(target)),
                client -> Blocking.call(() -> toExecute.apply(client)),
                client -> Mono.fromRunnable(() -> close(client)));
    }

    Mono<KubernetesClient> buildKubernetesClient(KubernetesTarget target) {
        Mono<Config> kubeConfig = getConfig(target);
        return kubeConfig.map(config -> {
                    // TODO: manage context switch
//            String context = target.getContext();
//            String namespace = target.getNamespace();
//
//            NamedContext namedContext = config.getContexts().stream().filter(c -> context.equals(c.getName())).findFirst().orElseThrow();
//            config.setCurrentContext(namedContext);
//            config.setNamespace(namespace);
//
//            io.fabric8.kubernetes.api.model.Config internalConfig = KubeConfigUtils.parseConfigFromString(kubeconfig);
//            Cluster currentCluster = KubeConfigUtils.getCluster(internalConfig, internalConfig.getContexts().stream().filter(c -> context.equals(c.getName())).findFirst().orElseThrow().getContext());
//            config.setMasterUrl(currentCluster.getServer());
//            config.setCaCertData(currentCluster.getCertificateAuthorityData());
//            config.setDisableHostnameVerification(currentCluster.getInsecureSkipTlsVerify() != null && currentCluster.getInsecureSkipTlsVerify());

                    // ⚠️ `getCurrentContext()` is null for any Config that does NOT come from a
                    // kubeconfig — hence for in-cluster mode, built by hand. This TRACE line
                    // made client creation fail with a NullPointerException, returned
                    // as 500 `UNKNOWN` to the REST client: measured on 2026-09-26 on k3d, `POST
                    // /jobs/{id}/runs` with a `mode: in-cluster` infrastructure. A trace must
                    // never be the breaking point of a path.
                    log.info("Using k8s {} with context {}", config.getMasterUrl(),
                            config.getCurrentContext() != null ? config.getCurrentContext().getName() : IN_CLUSTER);
//            config.setTlsVersions(new TlsVersion[]{TlsVersion.TLS_1_2, TlsVersion.TLS_1_3});
//            config.setTrustCerts(true);

                    config.setConnectionTimeout(CONNECTION_TIMEOUT);
                    config.setRequestTimeout(REQUEST_TIMEOUT);

                    // fabric8 8.0.0: the default HTTP client is no longer okhttp but
                    // kubernetes-httpclient-vertx-5, brought back in runtime scope by
                    // io.fabric8:kubernetes-client itself.
                    //
                    // We keep an explicit factory for one single reason: to cap again the
                    // concurrency to the apiserver, which is shared between all the tenants of the
                    // cluster. The Vertx5HttpClientBuilder default is 8192 per protocol AND 8192
                    // WebSocket connections. Everything is in KubernetesClientConcurrency, including
                    // why bounding http2MaxSize alone bounds nothing.
                    // UNTRUSTED target (tenant's cluster, 2026-10-24): the address policy is replayed at
                    // EACH construction, and the client connects to the validated address — a DNS that changes its
                    // answer afterwards (rebinding) no longer moves it. The name verified by TLS remains that of the URL.
                    io.vertx.core.Vertx pinned = pinnedVertx(target, config);
                    Vertx5HttpClientFactory clientFactory = pinned == null ? new Vertx5HttpClientFactory() {
                        @Override
                        protected void additionalConfig(WebClientOptions webClientOptions,
                                                        WebSocketClientOptions webSocketClientOptions,
                                                        PoolOptions poolOptions) {
                            configure(webClientOptions, webSocketClientOptions, poolOptions);
                        }
                    } : new Vertx5HttpClientFactory(pinned) {
                        @Override
                        protected void additionalConfig(WebClientOptions webClientOptions,
                                                        WebSocketClientOptions webSocketClientOptions,
                                                        PoolOptions poolOptions) {
                            configure(webClientOptions, webSocketClientOptions, poolOptions);
                        }
                    };
                    KubernetesApiMetrics metrics = this.apiMetrics;
                    KubernetesClient client;
                    try {
                        client = new KubernetesClientBuilder()
                                .withHttpClientFactory(clientFactory)
                                .withHttpClientBuilderConsumer(builder -> builder.addOrReplaceInterceptor(KubernetesApiMetrics.NAME, metrics))
                                .withConfig(config)
                                .build();
                    } catch (RuntimeException e) {
                        // Counter-review (E): a client that fails to build does not leave its Vert.x behind.
                        if (pinned != null) {
                            pinned.close();
                        }
                        throw e;
                    }
                    if (pinned != null) {
                        this.pinnedVertx.put(client, pinned);
                    }
                    return client;
                })
                .timeout(Duration.of(CLIENT_BUILD_TIMEOUT, ChronoUnit.MILLIS), Mono.error(new TimeoutException("Timeout after " + CLIENT_BUILD_TIMEOUT + " millis when building client")));
    }

    private void configure(WebClientOptions webClientOptions, WebSocketClientOptions webSocketClientOptions, PoolOptions poolOptions) {
        KubernetesClientConcurrency.apply(webClientOptions, webSocketClientOptions, poolOptions,
                maxConcurrentRequestsPerEndpoint, maxWatchConnectionsPerEndpoint);
        refuseRedirects(webClientOptions);
    }

    /**
     * The Vert.x of a pinned-address client, or {@code null} for a trusted target (or in-cluster:
     * the platform's apiserver). Policy refusal: {@link KubeconfigServerPolicy.RefusedServerException}.
     */
    io.vertx.core.Vertx pinnedVertx(KubernetesTarget target, Config config) {
        if (!target.isUntrusted() || !"kubeconfig".equalsIgnoreCase(target.getMode())) {
            return null;
        }
        KubeconfigServerPolicy.Pin pin = this.kubeconfigServerPolicy.pin(config.getMasterUrl());
        return pinnedVertx(pin);
    }

    /** A Vert.x whose resolver reads {@code <ip> <host>} first: the apiserver host is never asked of the DNS again. */
    static io.vertx.core.Vertx pinnedVertx(KubeconfigServerPolicy.Pin pin) {
        return io.vertx.core.Vertx.vertx(new io.vertx.core.VertxOptions()
                .setEventLoopPoolSize(1)
                .setWorkerPoolSize(2)
                .setAddressResolverOptions(new io.vertx.core.dns.AddressResolverOptions()
                        .setHostsValue(io.vertx.core.buffer.Buffer.buffer(pin.hostsLine()))));
    }

    /**
     * An apiserver never legitimately redirects: we follow NO redirection (security review
     * of 2026-10-01, N1). fabric8 8.0.0 calls {@code followAllRedirects()}, which
     * {@code Vertx5HttpClientBuilder} carries over as {@code setFollowRedirects(true)} BEFORE
     * {@code additionalConfig}; without this setting, a permitted apiserver (allow-listed device,
     * infrastructure) answering 302 to the low-code service, Keycloak or 169.254.169.254 was
     * followed with no address check at all — and {@code getLog} returned the body to the user.
     * Applies to ALL clients: devices and infrastructures.
     */
    static void refuseRedirects(WebClientOptions webClientOptions) {
        webClientOptions.setFollowRedirects(false);
    }

    private Mono<Config> getConfig(KubernetesTarget target) {
        String mode = target.getMode();
        Mono<Config> kubeConfig;
        try {
            // Cloud modes (gke / aks / eks) removed in S2. The product target is
            // self-hosting (k3s / kubeconfig / in-cluster), see docs/relaunch-plan.md, and
            // all the aws-* / azure-* / gcp-* modules had already been dropped at the S0 import
            // (backend/IMPORT.md SS2.2). They pulled a large volume of dependencies for dead
            // code; com.microsoft.azure:azure-spring-boot 2.3.5 is in addition an artifact of the
            // Boot 2.3 era that blocked the upgrade to Boot 4.
            if ("kubeconfig".equalsIgnoreCase(mode)) {
                kubeConfig = withStaticKubeconfig(target);
            } else if (IN_CLUSTER.equalsIgnoreCase(mode) || "frompod".equalsIgnoreCase(mode)) {
                kubeConfig = inCluster();
            } else {
                throw new RuntimeException("Unsupported kubeconfig mode " + mode);
            }

        } catch (Exception e) {
            log.error("Can not get k8s client", e);
            throw new RuntimeException(e);
        }
        return kubeConfig;
    }

//    //    protected Mono<Config> fromPod(String kubernetesServiceHost, String kubernetesServicePortHttps, String namespace) throws Exception {
//        String kubeconfigContents = fromPodAsYaml(kubernetesServiceHost, kubernetesServicePortHttps, namespace);
//        return Mono.just(Config.fromKubeconfig(kubeconfigContents));
//    }

//    protected String fromPodAsYaml(String kubernetesServiceHost, String kubernetesServicePortHttps, String namespace) throws IllegalAccessException, IOException {
//        if (StringUtils.isEmpty(kubernetesServiceHost) || StringUtils.isEmpty(kubernetesServicePortHttps)) {
//            throw new IllegalAccessException("Env vars KUBERNETES_SERVICE_HOST or KUBERNETES_SERVICE_PORT_HTTPS is not defined");
//        }
//
//        io.fabric8.kubernetes.api.model.Config result = Config.builder()
//                .withKind("Config")
//                .addNewCluster()
//                .withName("default-cluster")
//                .withNewCluster()
//                .withCertificateAuthorityData(inlineCaCert(IOUtils.toString(this.resourceLoader.getResource("file:/var/run/secrets/kubernetes.io/serviceaccount/ca.crt").getInputStream(), StandardCharsets.UTF_8)))
//                .withServer("https://" + kubernetesServiceHost + ":" + kubernetesServicePortHttps)
//                .endCluster()
//                .endCluster()
//                .addNewContext()
//                .withName("default-context")
//                .withNewContext()
//                .withCluster("default-cluster")
//                .withNamespace(namespace)
//                .withUser("default-user")
//                .endContext()
//                .endContext()
//                .withCurrentContext("default-context")
//                .addNewUser()
//                .withName("default-user")
//                .withNewUser()
//                .withToken(IOUtils.toString(this.resourceLoader.getResource("file:/var/run/secrets/kubernetes.io/serviceaccount/token").getInputStream(), StandardCharsets.UTF_8))
//                .endUser()
//                .endUser()
//                .build();
//
//        String kubeconfigContents = Serialization.yamlMapper().writeValueAsString(result);
//        return kubeconfigContents;
//    }
    /**
     * The "from the pod" client — the NOMINAL path on k3d, dev and prod (S6).
     *
     * <p>graal-api runs in the cluster with the {@code graal-api} ServiceAccount, whose Role
     * {@code graal-scheduler} is limited to {@code graal-run}. Until now the only way to launch a job
     * was a kubeconfig <em>in the database</em> ({@code target.kubeconfig}, mode {@code kubeconfig}): one
     * more secret to keep, and a token that has nothing to do with the one the pod already carries.
     * {@code frompod} was commented out; it is restored under the name {@code in-cluster}
     * ({@code frompod} is still accepted).</p>
     *
     * <p>The token is re-read on each call ({@code OAuthTokenProvider}): bound ServiceAccount
     * tokens expire (1 h) and the kubelet renews them on disk. Nothing is read from
     * the JVM environment beyond {@code KUBERNETES_SERVICE_HOST/PORT}, and the
     * {@code kubernetes.auth.tryServiceAccount=false} property set by the adapter has no effect here:
     * the configuration is built explicitly, never guessed.</p>
     */
    protected Mono<Config> inCluster() throws IOException {
        Path dir = Paths.get(System.getProperty(SERVICE_ACCOUNT_DIR_PROPERTY, SERVICE_ACCOUNT_DIR));
        String host = System.getenv("KUBERNETES_SERVICE_HOST");
        String port = System.getenv("KUBERNETES_SERVICE_PORT");
        if (host == null || host.isBlank() || port == null || port.isBlank() || !Files.isReadable(dir.resolve("token"))) {
            throw new IllegalStateException("In-cluster mode requested outside a pod: KUBERNETES_SERVICE_HOST/PORT missing or "
                    + dir.resolve("token") + " unreadable");
        }
        String masterUrl = "https://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + port;
        Config config = Config.empty();
        config.setMasterUrl(masterUrl);
        config.setCaCertFile(dir.resolve("ca.crt").toString());
        config.setOauthTokenProvider(() -> readServiceAccountFile(dir.resolve("token")));
        if (Files.isReadable(dir.resolve("namespace"))) {
            config.setNamespace(readServiceAccountFile(dir.resolve("namespace")));
        }
        config.setTrustCerts(false);
        log.info("In-cluster Kubernetes client: {} (ServiceAccount from {})", masterUrl, dir);
        return Mono.just(config);
    }

    private static String readServiceAccountFile(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The certificate authority of the graal-api cluster (ca.crt of its ServiceAccount), read once; empty outside a pod. */
    private volatile Optional<String> platformAuthority;

    private Optional<String> platformAuthority() {
        Optional<String> known = this.platformAuthority;
        if (known == null) {
            Path ca = Paths.get(System.getProperty(SERVICE_ACCOUNT_DIR_PROPERTY, SERVICE_ACCOUNT_DIR)).resolve("ca.crt");
            try {
                known = Files.isReadable(ca) ? Optional.of(Files.readString(ca, StandardCharsets.UTF_8)) : Optional.empty();
            } catch (IOException e) {
                known = Optional.empty();
            }
            this.platformAuthority = known;
        }
        return known;
    }

    /**
     * In-cluster mode: yes. graal-api outside a pod (workstation, k3d): yes, nothing to compare, as before.
     * Kubeconfig: same certificate authority as the pod's ServiceAccount ({@link PlatformCluster#sameAuthority}).
     */
    @Override
    public boolean isPlatformCluster(KubernetesTarget target) {
        if (target == null || !"kubeconfig".equalsIgnoreCase(target.getMode())) {
            return true;
        }
        Optional<String> platform = platformAuthority();
        if (platform.isEmpty()) {
            return true;
        }
        try {
            Config config = Config.fromKubeconfig(KubeconfigPolicy.withContext(withStaticKubeconfigAsYaml(target), target.getContext()));
            return PlatformCluster.sameAuthority(platform.get(), config.getCaCertData());
        } catch (Exception e) {
            log.warn("kubeconfig target unreadable, cannot compare its cluster with graal-api's: {}", e.getClass().getSimpleName());
            return false;
        }
    }

    protected Mono<Config> withStaticKubeconfig(KubernetesTarget target) throws IOException {
        // The context named by the target (2026-10-23): it was ignored, fabric8 always took
        // `current-context`. `default` (the field's default value) keeps this behavior.
        String kubeconfigContent = KubeconfigPolicy.withContext(withStaticKubeconfigAsYaml(target), target.getContext());
        Config kubeConfig = Config.fromKubeconfig(kubeconfigContent);
        return Mono.just(kubeConfig);
    }


    /**
     * The kubeconfig is inline YAML content ({@code base64:<yaml>} or plain YAML), nothing
     * else. No more resolution of any kind: neither {@code resolveEmbeddedValue} ({@code ${…}}), nor
     * {@code ResourceLoader} ({@code file:}, {@code http:}, {@code classpath:}) — it was a file
     * read and an SSRF inside graal-api (review of 2026-09-28, R0.4). Exec plugins and
     * references to local files are refused here too, for an infrastructure already in the database.
     */
    protected String withStaticKubeconfigAsYaml(KubernetesTarget target) throws IOException {
        return KubeconfigPolicy.requireAllowed(target.getKubeconfig());
    }

}

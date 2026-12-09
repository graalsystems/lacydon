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

    /** Mode de {@link KubernetesTarget#getMode()} : le ServiceAccount du pod (S6). */
    public static final String IN_CLUSTER = "in-cluster";
    public static final String SERVICE_ACCOUNT_DIR = "/var/run/secrets/kubernetes.io/serviceaccount";
    /** Surcharge du répertoire du ServiceAccount, pour les tests. */
    public static final String SERVICE_ACCOUNT_DIR_PROPERTY = "graal.kubernetes.serviceaccount-dir";

    public static final int CLIENT_BUILD_TIMEOUT = 2000;
    public static final int CONNECTION_TIMEOUT = 2000;
    public static final int REQUEST_TIMEOUT = 2000;
    public static final int CALL_TIMEOUT = 2000;

    /**
     * Requetes simultanees autorisees vers un apiserver. Borne explicite et CONFIGURABLE : elle se
     * regle par {@code graal.kubernetes.client.max-concurrent-requests-per-endpoint}, defaut 32,
     * la valeur que l'ancienne fabrique okhttp imposait via son {@code Dispatcher}. Traduction
     * exacte dans les deux protocoles : voir {@link KubernetesClientConcurrency}.
     */
    @Value("${graal.kubernetes.client.max-concurrent-requests-per-endpoint:"
            + KubernetesClientConcurrency.DEFAULT_MAX_CONCURRENT_REQUESTS_PER_ENDPOINT + "}")
    private int maxConcurrentRequestsPerEndpoint = KubernetesClientConcurrency.DEFAULT_MAX_CONCURRENT_REQUESTS_PER_ENDPOINT;

    /**
     * Connexions WebSocket simultanees (les watches) vers un apiserver. Se regle par
     * {@code graal.kubernetes.client.max-watch-connections-per-endpoint}, defaut 32.
     */
    @Value("${graal.kubernetes.client.max-watch-connections-per-endpoint:"
            + KubernetesClientConcurrency.DEFAULT_MAX_WATCH_CONNECTIONS_PER_ENDPOINT + "}")
    private int maxWatchConnectionsPerEndpoint = KubernetesClientConcurrency.DEFAULT_MAX_WATCH_CONNECTIONS_PER_ENDPOINT;

    /**
     * {@code graal.k8s.api.requests} : un intercepteur posé sur chaque client construit ici. Par setter
     * et facultatif : les tests construisent cette fabrique sans argument, et n'enregistrent rien.
     */
    private KubernetesApiMetrics apiMetrics = new KubernetesApiMetrics(null);

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.apiMetrics = new KubernetesApiMetrics(meterRegistry);
    }

    /**
     * La politique d'adresse rejouée pour une cible NON FIABLE (2026-10-24). Par setter et facultative :
     * les tests construisent cette fabrique sans argument (sans liste blanche, DNS réel).
     */
    private KubeconfigServerPolicy kubeconfigServerPolicy = KubeconfigServerPolicy.closed();

    @Autowired(required = false)
    public void setKubeconfigServerPolicy(KubeconfigServerPolicy kubeconfigServerPolicy) {
        this.kubeconfigServerPolicy = kubeconfigServerPolicy;
    }

    /** Le Vert.x propre d'un client à adresse épinglée, fermé avec lui. */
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
                    // Ne devrait plus arriver (création atomique, adopt) : on ferme l'ancien client et son Vert.x.
                    log.warn("Client Kubernetes remplacé dans le cache ({}) : l'ancien client est fermé", cause.name());
                } else {
                    log.debug("Closing client due to {}", cause.name());
                }
                close(removed);
            })
            .build();

    /**
     * Contre-revue (E) : les clients des cibles NON FIABLES (clusters de locataires, un Vert.x chacun) ne sont
     * pas éternels — bornés en nombre et fermés après une heure sans usage, client ET Vert.x. Un watch en cours
     * sur un client fermé se rouvre avec un client neuf (boucle de RunEventWatcher), qui rejoue la politique.
     */
    final Cache<KubernetesTarget, KubernetesClient> untrustedCache = CacheBuilder.newBuilder()
            .maximumSize(UNTRUSTED_CLIENTS_MAX)
            .expireAfterAccess(Duration.ofHours(1))
            .removalListener((RemovalListener<KubernetesTarget, KubernetesClient>) notification -> {
                if (notification.getValue() != null) {
                    log.debug("Fermeture du client d'une cible non fiable ({})", notification.getCause().name());
                    close(notification.getValue());
                }
            })
            .build();

    /** Clients de cibles non fiables gardés à la fois. */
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
            // Une infrastructure sans cible (kubeconfig, mode) : 400 nommé, plus un NPE du cache (500), 2026-10-05.
            return Mono.error(graal.systems.core.SharedErrorCodes.INFRASTRUCTURE_CONFIGURATION_ERROR.wrapAsException("no Kubernetes target"));
        }
        Cache<KubernetesTarget, KubernetesClient> clients = cacheFor(target);
        return Mono.defer(() -> {
            KubernetesClient cached = clients.getIfPresent(target);
            if (cached != null) {
                return Mono.just(cached);
            }
            // Création atomique : les appels simultanés d'une même cible partagent UNE construction.
            return this.inflight.computeIfAbsent(target, t -> Mono.defer(() -> {
                        KubernetesClient again = clients.getIfPresent(t);
                        return again != null ? Mono.just(again)
                                : this.buildKubernetesClient(t).map(built -> adopt(clients, t, built));
                    })
                    .doFinally(signal -> this.inflight.remove(t))
                    .cache());
        });
    }

    /** Constructions en cours, une par cible. */
    private final java.util.concurrent.ConcurrentMap<KubernetesTarget, Mono<KubernetesClient>> inflight = new java.util.concurrent.ConcurrentHashMap<>();

    /** Garde {@code built} s'il est le premier ; sinon le ferme (client + Vert.x) et rend celui déjà en cache. */
    private KubernetesClient adopt(Cache<KubernetesTarget, KubernetesClient> clients, KubernetesTarget target, KubernetesClient built) {
        KubernetesClient previous = clients.asMap().putIfAbsent(target, built);
        if (previous == null) {
            return built;
        }
        log.warn("Deux clients Kubernetes construits pour la même cible : le second est fermé");
        close(built);
        return previous;
    }

    /**
     * Un client NEUF, hors du cache, fermé après usage : la vérification d'une cible qui n'est peut-être
     * pas encore enregistrée (création, PATCH, {@code POST /infrastructures/{id}/check}) ne doit pas
     * laisser un client éternel par essai dans le cache. Une erreur de construction (kubeconfig refusé,
     * mode in-cluster hors d'un pod…) part en erreur du {@link Mono}, jamais en exception levée.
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

                    // ⚠️ `getCurrentContext()` est null pour toute Config qui ne vient PAS d'un
                    // kubeconfig — donc pour le mode in-cluster, construit à la main. Cette ligne de
                    // TRACE faisait échouer la création du client par un NullPointerException, rendu
                    // en 500 `UNKNOWN` au client REST : mesuré le 2026-09-26 sur k3d, `POST
                    // /jobs/{id}/runs` avec une infrastructure `mode: in-cluster`. Une trace ne doit
                    // jamais être le point de rupture d'un chemin.
                    log.info("Using k8s {} with context {}", config.getMasterUrl(),
                            config.getCurrentContext() != null ? config.getCurrentContext().getName() : IN_CLUSTER);
//            config.setTlsVersions(new TlsVersion[]{TlsVersion.TLS_1_2, TlsVersion.TLS_1_3});
//            config.setTrustCerts(true);

                    config.setConnectionTimeout(CONNECTION_TIMEOUT);
                    config.setRequestTimeout(REQUEST_TIMEOUT);

                    // fabric8 8.0.0 : le client HTTP par defaut n'est plus okhttp mais
                    // kubernetes-httpclient-vertx-5, ramene en scope runtime par
                    // io.fabric8:kubernetes-client lui-meme.
                    //
                    // On garde une fabrique explicite pour une seule raison : replafonner la
                    // concurrence vers l'apiserver, qui est partage entre tous les locataires du
                    // cluster. Le defaut de Vertx5HttpClientBuilder est 8192 par protocole ET 8192
                    // connexions WebSocket. Tout est dans KubernetesClientConcurrency, y compris
                    // pourquoi borner http2MaxSize seul ne borne rien.
                    // Cible NON FIABLE (cluster du locataire, 2026-10-24) : la politique d'adresse est rejouée à
                    // CHAQUE construction, et le client se connecte à l'adresse validée — un DNS qui change de
                    // réponse ensuite (rebinding) ne le déplace plus. Le nom vérifié par TLS reste celui de l'URL.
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
                        // Contre-revue (E) : un client qui ne se construit pas ne laisse pas son Vert.x derrière lui.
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
     * Le Vert.x d'un client à adresse épinglée, ou {@code null} pour une cible de confiance (ou in-cluster :
     * l'apiserver de la plateforme). Refus de la politique : {@link KubeconfigServerPolicy.RefusedServerException}.
     */
    io.vertx.core.Vertx pinnedVertx(KubernetesTarget target, Config config) {
        if (!target.isUntrusted() || !"kubeconfig".equalsIgnoreCase(target.getMode())) {
            return null;
        }
        KubeconfigServerPolicy.Pin pin = this.kubeconfigServerPolicy.pin(config.getMasterUrl());
        return pinnedVertx(pin);
    }

    /** Un Vert.x dont le résolveur lit d'abord {@code <ip> <hôte>} : l'hôte de l'apiserver n'est plus jamais demandé au DNS. */
    static io.vertx.core.Vertx pinnedVertx(KubeconfigServerPolicy.Pin pin) {
        return io.vertx.core.Vertx.vertx(new io.vertx.core.VertxOptions()
                .setEventLoopPoolSize(1)
                .setWorkerPoolSize(2)
                .setAddressResolverOptions(new io.vertx.core.dns.AddressResolverOptions()
                        .setHostsValue(io.vertx.core.buffer.Buffer.buffer(pin.hostsLine()))));
    }

    /**
     * Un apiserver ne redirige jamais légitimement : on ne suit AUCUNE redirection (revue sécurité
     * du 2026-10-01, N1). fabric8 8.0.0 appelle {@code followAllRedirects()}, que
     * {@code Vertx5HttpClientBuilder} reporte en {@code setFollowRedirects(true)} AVANT
     * {@code additionalConfig} ; sans ce réglage, un apiserver permis (device en liste blanche,
     * infrastructure) qui répond 302 vers le service low-code, Keycloak ou 169.254.169.254 était
     * suivi sans aucun contrôle d'adresse — et {@code getLog} rendait le corps à l'utilisateur.
     * Vaut pour TOUS les clients : devices et infrastructures.
     */
    static void refuseRedirects(WebClientOptions webClientOptions) {
        webClientOptions.setFollowRedirects(false);
    }

    private Mono<Config> getConfig(KubernetesTarget target) {
        String mode = target.getMode();
        Mono<Config> kubeConfig;
        try {
            // Modes cloud (gke / aks / eks) retires au S2. La cible produit est
            // l'auto-hebergement (k3s / kubeconfig / in-cluster), cf. docs/plan-relance.md, et
            // tous les modules aws-* / azure-* / gcp-* avaient deja ete ecartes a l'import S0
            // (backend/IMPORT.md SS2.2). Ils tiraient un gros volume de dependances pour du code
            // mort ; com.microsoft.azure:azure-spring-boot 2.3.5 est en plus un artefact de l'ere
            // Boot 2.3 qui bloquait la montee vers Boot 4.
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
     * Le client « depuis le pod » — le chemin NOMINAL sur k3d, dev et prod (S6).
     *
     * <p>graal-api tourne dans le cluster avec le ServiceAccount {@code graal-api}, dont le Role
     * {@code graal-scheduler} est borné à {@code graal-run}. Jusqu'ici la seule façon de lancer un job
     * était un kubeconfig <em>en base</em> ({@code target.kubeconfig}, mode {@code kubeconfig}) : un
     * secret de plus à garder, et un jeton qui n'a rien à voir avec celui que le pod porte déjà.
     * {@code frompod} était commenté ; il est rétabli sous le nom {@code in-cluster}
     * ({@code frompod} reste accepté).</p>
     *
     * <p>Le jeton est relu à chaque appel ({@code OAuthTokenProvider}) : les jetons liés de
     * ServiceAccount expirent (1 h) et le kubelet les renouvelle sur disque. Rien n'est lu de
     * l'environnement de la JVM au-delà de {@code KUBERNETES_SERVICE_HOST/PORT}, et la propriété
     * {@code kubernetes.auth.tryServiceAccount=false} posée par l'adaptateur n'a aucun effet ici :
     * la configuration est construite explicitement, jamais devinée.</p>
     */
    protected Mono<Config> inCluster() throws IOException {
        Path dir = Paths.get(System.getProperty(SERVICE_ACCOUNT_DIR_PROPERTY, SERVICE_ACCOUNT_DIR));
        String host = System.getenv("KUBERNETES_SERVICE_HOST");
        String port = System.getenv("KUBERNETES_SERVICE_PORT");
        if (host == null || host.isBlank() || port == null || port.isBlank() || !Files.isReadable(dir.resolve("token"))) {
            throw new IllegalStateException("Mode in-cluster demandé hors d'un pod : KUBERNETES_SERVICE_HOST/PORT absents ou "
                    + dir.resolve("token") + " illisible");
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
        log.info("Client Kubernetes in-cluster : {} (ServiceAccount de {})", masterUrl, dir);
        return Mono.just(config);
    }

    private static String readServiceAccountFile(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** L'autorité de certification du cluster de graal-api (ca.crt de son ServiceAccount), lue une fois ; vide hors d'un pod. */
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
     * Mode in-cluster : oui. graal-api hors d'un pod (poste, k3d) : oui, rien à comparer, comme avant. Kubeconfig : même
     * autorité de certification que le ServiceAccount du pod ({@link PlatformCluster#sameAuthority}).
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
            log.warn("cible kubeconfig illisible pour comparer son cluster à celui de graal-api : {}", e.getClass().getSimpleName());
            return false;
        }
    }

    protected Mono<Config> withStaticKubeconfig(KubernetesTarget target) throws IOException {
        // Le contexte nommé par la cible (2026-10-23) : il était ignoré, fabric8 prenait toujours
        // `current-context`. `default` (la valeur par défaut du champ) garde ce comportement.
        String kubeconfigContent = KubeconfigPolicy.withContext(withStaticKubeconfigAsYaml(target), target.getContext());
        Config kubeConfig = Config.fromKubeconfig(kubeconfigContent);
        return Mono.just(kubeConfig);
    }


    /**
     * Le kubeconfig est un contenu YAML en ligne ({@code base64:<yaml>} ou YAML en clair), rien
     * d'autre. Plus aucune resolution : ni {@code resolveEmbeddedValue} ({@code ${…}}), ni
     * {@code ResourceLoader} ({@code file:}, {@code http:}, {@code classpath:}) — c'etait une lecture
     * de fichiers et une SSRF dans graal-api (revue du 2026-09-28, R0.4). Les exec-plugins et les
     * references a des fichiers locaux sont refuses ici aussi, pour une infrastructure deja en base.
     */
    protected String withStaticKubeconfigAsYaml(KubernetesTarget target) throws IOException {
        return KubeconfigPolicy.requireAllowed(target.getKubeconfig());
    }

}

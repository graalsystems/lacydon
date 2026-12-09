package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.core.EndpointKeys;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import graal.systems.core.Utils;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.Endpoint;
import graal.systems.system.InstanceType;
import graal.systems.system.LogEntry;
import graal.systems.system.PagedLogs;
import graal.systems.system.Project;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.EndpointSchedulerAdapter;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.netty.channel.ChannelOption;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.client.HttpClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Le serving de modèles (F7.4, ADR 0063) : un endpoint = une NetworkPolicy, un Deployment et un Service
 * dans {@code graal-run}, créés par graal-api — ni CRD (KServe exclu par l'ADR 0018), ni Secret, ni
 * ServiceAccount, ni Ingress.
 *
 * <ul>
 *   <li><strong>Pod</strong> ({@code endpoint.deployment.yaml.ftl}) : init {@code fetch-model} (l'archive de
 *       la version du registre, par graal-api), {@code server} (MLServer, runtime MLflow, sur 127.0.0.1),
 *       {@code guard} (Envoy, seul port, n'admet que l'identifiant dérivé de graal-api) ;</li>
 *   <li><strong>Répliques</strong> : {@code endpoint.replicas} (1 à la création) ; démarrer, arrêter,
 *       mettre à l'échelle = {@code patch} de {@code spec.replicas} (le Role n'accorde pas
 *       {@code deployments/scale}) ;</li>
 *   <li><strong>Appel</strong> : graal-api relaie vers {@code http://<nom>.<namespace>.svc:8443} avec
 *       l'identifiant dérivé ; le droit est vérifié avant, par {@code EndpointManager}.</li>
 * </ul>
 *
 * <p>Types servis, et leur serveur (conteneur {@code server}, toujours joint sur 127.0.0.1:8080 par le garde) :</p>
 * <ul>
 *   <li>{@code mlflow}, et {@code sklearn}/{@code xgboost}/{@code lightgbm} quand le modèle vient du registre
 *       MLflow : <strong>MLServer</strong> (runtime MLflow) ;</li>
 *   <li>{@code tfserving} : <strong>TF Serving</strong> ({@code runtime-images/tfserving}) — l'archive de la
 *       version doit contenir un SavedModel ({@code saved_model.pb}), servi sous le nom {@code model} ;</li>
 *   <li>{@code torchserve} : <strong>TorchServe</strong> ({@code runtime-images/torchserve}) — l'archive doit
 *       contenir une archive {@code .mar} (torch-model-archiver), servie sous le nom {@code model}.</li>
 * </ul>
 * <p>Le legacy servait ces deux derniers par KServe ; ici, même enveloppe que MLServer (Deployment, Service,
 * garde, relais). Les autres types répondent 501 {@code endpoints/<type>}.</p>
 */
@Slf4j
@Service
public class KubernetesEndpointSchedulerAdapter implements EndpointSchedulerAdapter {

    public static final String MLSERVER = "mlserver";
    public static final String TFSERVING = "tfserving";
    public static final String TORCHSERVE = "torchserve";
    public static final String GUARD = "unit-guard";
    /** Les types servis par MLServer (runtime MLflow). */
    public static final Set<String> MLSERVER_TYPES = Set.of("mlflow", "sklearn", "xgboost", "lightgbm");
    public static final Set<String> SERVED_TYPES = Set.of("mlflow", "sklearn", "xgboost", "lightgbm", TFSERVING, TORCHSERVE);
    /** Le nom sous lequel chaque serveur expose le modèle de l'endpoint. */
    static final String MODEL_NAME = "model";
    static final int GUARD_PORT = 8443;
    static final int MAX_REPLICAS = 10;

    private final KubernetesClientFactory kubernetesClientFactory;
    private final FreemarkerRenderer freemarkerRenderer;
    private final InfrastructureManagerInputPort infrastructureManagerInputPort;
    private final InstanceTypeManagerInputPort instanceTypeManagerInputPort;
    private final KubernetesUtils kubernetesUtils;
    private final NamespaceUtils namespaceUtils;
    private final RuntimeImageResolver runtimeImageResolver;
    private final RunNetworkPolicies runNetworkPolicies;
    private final EndpointKeys endpointKeys;
    private final String apiInternalUrl;
    private final String upstream;
    private final String runnerServiceAccount;
    private WebClient client;
    private final JsonMapper json = JsonMapper.builder().build();

    @Autowired
    public KubernetesEndpointSchedulerAdapter(KubernetesClientFactory kubernetesClientFactory,
                                              FreemarkerRenderer freemarkerRenderer,
                                              InfrastructureManagerInputPort infrastructureManagerInputPort,
                                              InstanceTypeManagerInputPort instanceTypeManagerInputPort,
                                              KubernetesUtils kubernetesUtils,
                                              NamespaceUtils namespaceUtils,
                                              RuntimeImageResolver runtimeImageResolver,
                                              RunNetworkPolicies runNetworkPolicies,
                                              EndpointKeys endpointKeys,
                                              @Value("${graal.api.internal-url:}") String apiInternalUrl,
                                              @Value("${graal.serving.upstream:http://%s.%s.svc:8443}") String upstream,
                                              @Value("${graal.run.service-account:graal-runner}") String runnerServiceAccount,
                                              @Value("${graal.serving.timeout:PT60S}") Duration timeout) {
        this.kubernetesClientFactory = kubernetesClientFactory;
        this.freemarkerRenderer = freemarkerRenderer;
        this.infrastructureManagerInputPort = infrastructureManagerInputPort;
        this.instanceTypeManagerInputPort = instanceTypeManagerInputPort;
        this.kubernetesUtils = kubernetesUtils;
        this.namespaceUtils = namespaceUtils;
        this.runtimeImageResolver = runtimeImageResolver;
        this.runNetworkPolicies = runNetworkPolicies;
        this.endpointKeys = endpointKeys;
        this.apiInternalUrl = StringUtils.removeEnd(StringUtils.trimToEmpty(apiInternalUrl), "/");
        this.upstream = upstream;
        this.runnerServiceAccount = runnerServiceAccount;
        HttpClient http = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10_000)
                .responseTimeout(timeout)
                .followRedirect(false);
        this.client = WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(http))
                .exchangeStrategies(ExchangeStrategies.builder()
                        .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(16 * 1024 * 1024)).build())
                .build();
    }

    /**
     * Serveur d'inférence d'un endpoint, joint par graal-api : client instrumenté (span client,
     * traceparent). Facultatif (tests construits à la main).
     */
    @Autowired(required = false)
    public void setObservationRegistry(io.micrometer.observation.ObservationRegistry observationRegistry) {
        this.client = graal.systems.core.metrics.InternalClients.instrument(this.client.mutate(), observationRegistry, "endpoint").build();
    }

    /** Le nom du Deployment et du Service : une lettre d'abord (DNS-1035). */
    static String resourceName(String endpointId) {
        return "ep-" + Utils.sig40(endpointId);
    }

    static Map<String, String> labels(Tenant tenant, Endpoint endpoint) {
        Map<String, String> labels = new HashMap<>();
        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
        labels.put(KubernetesUtils.ENDPOINT_ID, endpoint.getId());
        return labels;
    }

    /**
     * Le serveur d'un type d'endpoint, qui est aussi le nom de la clé de son image
     * ({@code graal.runtime.images.<serveur>}) ; 501 {@code endpoints/<type>} pour un type non servi.
     */
    static String server(String type) {
        if (type != null && MLSERVER_TYPES.contains(type)) {
            return MLSERVER;
        }
        if (TFSERVING.equals(type) || TORCHSERVE.equals(type)) {
            return type;
        }
        throw new FeatureDisabledException("endpoints/" + type);
    }

    /**
     * Le type et les images AVANT tout objet du cluster : un endpoint qui ne peut pas être servi répond 501.
     * L'image MLServer est exigée pour tous les types : elle porte l'init {@code fetch-model} (Python), que
     * l'image de TF Serving n'a pas.
     */
    @Override
    public Mono<Void> validate(Tenant tenant, Project project, Endpoint endpoint) {
        return Mono.fromRunnable(() -> {
            this.runtimeImageResolver.require(server(endpoint.getType()));
            this.runtimeImageResolver.require(MLSERVER);
            this.runtimeImageResolver.require(GUARD);
            if (!this.endpointKeys.enabled()) {
                throw new FeatureDisabledException("endpoints");
            }
            if (this.apiInternalUrl.isEmpty() && StringUtils.isBlank(internalUrlOf(tenant))) {
                throw StandardErrorCodes.INFRASTRUCTURE_CONFIGURATION_ERROR.wrapAsException();
            }
        });
    }

    private static String internalUrlOf(Tenant tenant) {
        if (tenant.getMetadata() == null) {
            return null;
        }
        Object internal = tenant.getMetadata().any().getOrDefault("api-endpoint-internal", tenant.getMetadata().any().get("api-endpoint"));
        return internal == null ? null : StringUtils.removeEnd(internal.toString().trim(), "/");
    }

    /** L'URL du modèle de l'endpoint telle que l'init {@code fetch-model} la joint. */
    String modelUrl(Tenant tenant, Endpoint endpoint) {
        String base = this.apiInternalUrl.isEmpty() ? internalUrlOf(tenant) : this.apiInternalUrl;
        return base + "/serving/" + tenant.getId() + "/" + endpoint.getId() + "/model.zip";
    }

    /** La configuration d'Envoy du garde d'un endpoint MLServer. */
    static String guardConfig(String serveKey) {
        return guardConfig(serveKey, MLSERVER);
    }

    /**
     * La configuration d'Envoy du garde, en JSON (accepté par {@code --config-yaml}) : un seul en-tête admis,
     * relayé vers le serveur sur 127.0.0.1:8080. Pour TorchServe, une route de plus, et une seule : {@code GET}
     * exact de {@code /models/model} vers son API de gestion (127.0.0.1:8081), qui décrit le modèle — la
     * métadonnée relayée ; rien d'autre de l'API de gestion (workers, retrait) n'est joignable.
     */
    static String guardConfig(String serveKey, String server) {
        Map<String, Object> authorized = Map.of("name", "authorization", "string_match", Map.of("exact", "Bearer " + serveKey));
        List<Object> routes = new ArrayList<>();
        if (TORCHSERVE.equals(server)) {
            Map<String, Object> describe = new LinkedHashMap<>();
            describe.put("match", Map.of("path", "/models/" + MODEL_NAME, "headers", List.of(authorized,
                    Map.of("name", ":method", "string_match", Map.of("exact", "GET")))));
            describe.put("route", Map.of("cluster", "management", "timeout", "60s"));
            describe.put("request_headers_to_remove", List.of("authorization"));
            routes.add(describe);
        }
        Map<String, Object> allowed = new LinkedHashMap<>();
        allowed.put("match", Map.of("prefix", "/", "headers", List.of(authorized)));
        allowed.put("route", Map.of("cluster", "model", "timeout", "60s"));
        allowed.put("request_headers_to_remove", List.of("authorization"));
        routes.add(allowed);
        Map<String, Object> refused = Map.of("match", Map.of("prefix", "/"),
                "direct_response", Map.of("status", 401, "body", Map.of("inline_string", "unauthorized\n")));
        routes.add(refused);
        Map<String, Object> manager = new LinkedHashMap<>();
        manager.put("@type", "type.googleapis.com/envoy.extensions.filters.network.http_connection_manager.v3.HttpConnectionManager");
        manager.put("stat_prefix", "guard");
        manager.put("codec_type", "AUTO");
        manager.put("route_config", Map.of("name", "local", "virtual_hosts",
                List.of(Map.of("name", "model", "domains", List.of("*"), "routes", routes))));
        manager.put("http_filters", List.of(Map.of("name", "envoy.filters.http.router",
                "typed_config", Map.of("@type", "type.googleapis.com/envoy.extensions.filters.http.router.v3.Router"))));
        Map<String, Object> listener = Map.of(
                "name", "guard",
                "address", Map.of("socket_address", Map.of("address", "0.0.0.0", "port_value", GUARD_PORT)),
                "filter_chains", List.of(Map.of("filters", List.of(Map.of(
                        "name", "envoy.filters.network.http_connection_manager", "typed_config", manager)))));
        List<Object> clusters = new ArrayList<>();
        clusters.add(localCluster("model", 8080));
        if (TORCHSERVE.equals(server)) {
            clusters.add(localCluster("management", 8081));
        }
        return JsonMapper.builder().build().writeValueAsString(Map.of("static_resources",
                Map.of("listeners", List.of(listener), "clusters", clusters)));
    }

    private static Map<String, Object> localCluster(String name, int port) {
        return Map.of(
                "name", name,
                "type", "STATIC",
                "connect_timeout", "5s",
                "load_assignment", Map.of("cluster_name", name, "endpoints", List.of(Map.of("lb_endpoints",
                        List.of(Map.of("endpoint", Map.of("address", Map.of("socket_address",
                                Map.of("address", "127.0.0.1", "port_value", port)))))))));
    }

    static int replicas(Endpoint endpoint) {
        Integer replicas = endpoint.getReplicas();
        return replicas == null ? 1 : Math.max(0, Math.min(MAX_REPLICAS, replicas));
    }

    Map<String, Object> model(Tenant tenant, Project project, Endpoint endpoint, Map<String, InstanceType> instanceTypes, String namespace) {
        Map<String, Object> root = new HashMap<>();
        root.put("tenant", tenant);
        root.put("project", project);
        root.put("endpoint", endpoint);
        root.put("instanceTypes", instanceTypes);
        root.put("name", resourceName(endpoint.getId()));
        root.put("namespace", namespace);
        root.put("replicas", replicas(endpoint));
        String server = server(endpoint.getType());
        root.put("server", server);
        root.put("serverImage", this.runtimeImageResolver.require(server));
        root.put("mlserverImage", this.runtimeImageResolver.require(MLSERVER));
        root.put("guardImage", this.runtimeImageResolver.require(GUARD));
        root.put("modelUrl", modelUrl(tenant, endpoint));
        root.put("modelToken", this.endpointKeys.derive(EndpointKeys.Purpose.MODEL, tenant.getId(), endpoint.getId()));
        root.put("guardConfig", guardConfig(this.endpointKeys.derive(EndpointKeys.Purpose.SERVE, tenant.getId(), endpoint.getId()), server));
        root.put("runnerServiceAccount", this.runnerServiceAccount);
        // La NetworkPolicy de run choisit ses pods par `run.id` : pour un endpoint, son id. Entrée : les pods de graal-api.
        root.put("run", Map.of("id", endpoint.getId()));
        root.put("ingressPodLabels", this.runNetworkPolicies.platformApiLabels());
        if (this.runTelemetry != null) {
            // F9.8 : le serveur d'inférence reçoit OTEL_* (nom graal-endpoint, identifiants en attributs).
            Map<String, String> ids = new java.util.LinkedHashMap<>();
            ids.put("graal.tenant.id", tenant.getId());
            ids.put("graal.project.id", project == null ? null : project.getId());
            ids.put("graal.endpoint.id", endpoint.getId());
            root.put("otel", this.runTelemetry.env("graal-endpoint", ids));
        }
        return root;
    }

    /** F9.8 (ADR 0053) : variables OTEL_* du serveur. Absent (tests construits à la main) : le défaut du gabarit. */
    @Autowired(required = false)
    private RunTelemetry runTelemetry;

    /** La cible où DÉPLOYER : {@link #target}, plus le refus des charges servies (revue du 2026-10-24, {@link RelayedWorkloads}). */
    private Mono<KubernetesTarget> deployableTarget(Tenant tenant, Endpoint endpoint) {
        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, endpoint.getInfrastructureId())
                .switchIfEmpty(Mono.error(StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.wrapAsException(endpoint.getInfrastructureId())))
                .flatMap(infrastructure -> {
                    Optional<graal.systems.core.InternalException> refused = RelayedWorkloads.refusal(tenant, infrastructure, this.namespaceUtils, "endpoint", this.kubernetesClientFactory);
                    if (refused.isPresent()) {
                        return Mono.error(refused.get());
                    }
                    return infrastructure.getTarget() instanceof KubernetesTarget target
                            ? Mono.just(target)
                            : Mono.error(StandardErrorCodes.INFRASTRUCTURE_CONFIGURATION_ERROR.wrapAsException());
                });
    }

    private Mono<KubernetesTarget> target(Tenant tenant, Endpoint endpoint) {
        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, endpoint.getInfrastructureId())
                .switchIfEmpty(Mono.error(StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.wrapAsException(endpoint.getInfrastructureId())))
                .flatMap(infrastructure -> infrastructure.getTarget() instanceof KubernetesTarget target
                        ? Mono.just(target)
                        : Mono.error(StandardErrorCodes.INFRASTRUCTURE_CONFIGURATION_ERROR.wrapAsException()));
    }

    @Override
    public Mono<Endpoint> create(Tenant tenant, Project project, Endpoint endpoint) {
        return validate(tenant, project, endpoint)
                .then(Mono.zip(deployableTarget(tenant, endpoint),
                        this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(InstanceType::getId)))
                .flatMap(t2 -> {
                    if (endpoint.getInstanceType() == null || !t2.getT2().containsKey(endpoint.getInstanceType())) {
                        return Mono.error(graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                                "instance_type", "a known instance type", String.valueOf(endpoint.getInstanceType())));
                    }
                    return this.kubernetesClientFactory.usingKubeClient(t2.getT1(), kubernetesClient -> {
                        String namespace = this.namespaceUtils.getRunNamespace(tenant, t2.getT1());
                        Map<String, Object> root = model(tenant, project, endpoint, t2.getT2(), namespace);
                        this.runNetworkPolicies.deploy(kubernetesClient, this.freemarkerRenderer, root, namespace, Utils.sig40(endpoint.getId()),
                                this.runNetworkPolicies.platformNamespace(), () -> {
                                    Deployment deployment = kubernetesClient.apps().deployments().inNamespace(namespace)
                                            .load(this.freemarkerRenderer.renderFromTemplate("endpoint.deployment.yaml.ftl", root)).item();
                                    return kubernetesClient.apps().deployments().inNamespace(namespace).resource(deployment).create();
                                });
                        io.fabric8.kubernetes.api.model.Service service = kubernetesClient.services().inNamespace(namespace)
                                .load(this.freemarkerRenderer.renderFromTemplate("endpoint.service.yaml.ftl", root)).item();
                        kubernetesClient.services().inNamespace(namespace).resource(service).create();
                        endpoint.setReplicas(replicas(endpoint));
                        return endpoint;
                    }).subscribeOn(Schedulers.boundedElastic());
                });
    }

    private Mono<Long> scale(Tenant tenant, Endpoint endpoint, int replicas) {
        return target(tenant, endpoint).flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
                    String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                    // `replicas` par patch, pas `scale()` : la sous-ressource deployments/scale n'est pas accordée.
                    return kubernetesClient.apps().deployments().inNamespace(namespace).withLabels(labels(tenant, endpoint))
                            .resources()
                            .map(d -> d.edit(deployment -> {
                                deployment.getSpec().setReplicas(replicas);
                                return deployment;
                            }))
                            // `.toList().size()`, PAS `.count()` : sur un flux de taille connue, Stream.count() saute le
                            // `map` — le PATCH de `replicas` ne partait JAMAIS (relevé le 2026-10-19 avec les flux gérés).
                            .toList().size();
                }).subscribeOn(Schedulers.boundedElastic()))
                .map(Integer::longValue)
                .flatMap(count -> count == 0
                        ? Mono.error(StandardErrorCodes.ENDPOINT_NOT_FOUND.wrapAsException(endpoint.getId()))
                        : Mono.just(count));
    }

    @Override
    public Mono<Void> start(Tenant tenant, Project project, Endpoint endpoint) {
        return scale(tenant, endpoint, Math.max(1, replicas(endpoint))).then();
    }

    @Override
    public Mono<Void> stop(Tenant tenant, Project project, Endpoint endpoint) {
        return scale(tenant, endpoint, 0).then();
    }

    /** Une modification : seules les répliques touchent le cluster (le modèle d'un endpoint ne change pas). */
    @Override
    public Mono<Void> update(Tenant tenant, Project project, Endpoint endpoint) {
        return scale(tenant, endpoint, replicas(endpoint)).then();
    }

    @Override
    public Mono<Void> delete(Tenant tenant, Project project, Endpoint endpoint) {
        if (endpoint.getInfrastructureId() == null) {
            return Mono.empty();
        }
        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, endpoint.getInfrastructureId())
                .flatMap(infrastructure -> infrastructure.getTarget() instanceof KubernetesTarget target
                        ? this.kubernetesClientFactory.usingKubeClientWhen(target, kubernetesClient ->
                        this.kubernetesUtils.deleteAllResourcesWithLabels(kubernetesClient, this.namespaceUtils.getRunNamespace(tenant, target), labels(tenant, endpoint)))
                        : Mono.empty())
                .then();
    }

    /**
     * {@code running} (au moins une réplique prête, toutes voulues prêtes), {@code starting},
     * {@code stopped} (0 voulue), {@code failed} (un conteneur en échec d'image ou en boucle), {@code unknown}
     * (aucun Deployment : endpoint d'avant le serving, ou supprimé à la main).
     */
    @Override
    public Mono<String> findStatus(Tenant tenant, Project project, Endpoint endpoint) {
        return target(tenant, endpoint).flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
            String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
            List<Deployment> deployments = kubernetesClient.apps().deployments().inNamespace(namespace)
                    .withLabels(labels(tenant, endpoint)).list().getItems();
            if (deployments.isEmpty()) {
                return "unknown";
            }
            List<Pod> pods = kubernetesClient.pods().inNamespace(namespace).withLabels(labels(tenant, endpoint)).list().getItems();
            return status(deployments.get(0), pods);
        }).subscribeOn(Schedulers.boundedElastic()));
    }

    static String status(Deployment deployment, List<Pod> pods) {
        int wanted = deployment.getSpec() == null || deployment.getSpec().getReplicas() == null ? 1 : deployment.getSpec().getReplicas();
        int ready = deployment.getStatus() == null || deployment.getStatus().getReadyReplicas() == null ? 0 : deployment.getStatus().getReadyReplicas();
        if (wanted == 0) {
            return "stopped";
        }
        for (Pod pod : pods) {
            if (pod.getStatus() == null) {
                continue;
            }
            List<ContainerStatus> statuses = new ArrayList<>();
            if (pod.getStatus().getInitContainerStatuses() != null) {
                statuses.addAll(pod.getStatus().getInitContainerStatuses());
            }
            if (pod.getStatus().getContainerStatuses() != null) {
                statuses.addAll(pod.getStatus().getContainerStatuses());
            }
            for (ContainerStatus status : statuses) {
                String reason = status.getState() != null && status.getState().getWaiting() != null ? status.getState().getWaiting().getReason() : null;
                if (reason != null && Set.of("CrashLoopBackOff", "ImagePullBackOff", "ErrImagePull", "CreateContainerConfigError", "InvalidImageName").contains(reason)) {
                    return "failed";
                }
            }
        }
        return ready >= wanted ? "running" : "starting";
    }

    /** Les dernières lignes de {@code fetch-model} et de {@code server} de chaque pod (pas de pagination : curseur nul). */
    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, Project project, Endpoint endpoint, String cursor) {
        return target(tenant, endpoint).flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
            String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
            List<LogEntry> entries = new ArrayList<>();
            for (Pod pod : kubernetesClient.pods().inNamespace(namespace).withLabels(labels(tenant, endpoint)).list().getItems()) {
                for (String container : List.of("fetch-model", "server")) {
                    String text;
                    try {
                        text = kubernetesClient.pods().inNamespace(namespace).withName(pod.getMetadata().getName())
                                .inContainer(container).tailingLines(500).withPrettyOutput().getLog(true);
                    } catch (RuntimeException e) {
                        continue;
                    }
                    for (String line : text == null ? new String[0] : text.split("\n")) {
                        if (line.isBlank()) {
                            continue;
                        }
                        LogEntry entry = new LogEntry();
                        int space = line.indexOf(' ');
                        Instant at = null;
                        if (space > 0) {
                            try {
                                at = Instant.parse(line.substring(0, space));
                                line = line.substring(space + 1);
                            } catch (RuntimeException ignored) {
                                // ligne sans horodatage
                            }
                        }
                        entry.setAt(at);
                        entry.setMessage(line);
                        entry.setSource(pod.getMetadata().getName() + "/" + container);
                        entry.setLevel("INFO");
                        entries.add(entry);
                    }
                }
            }
            PagedLogs logs = new PagedLogs();
            logs.setLogs(entries);
            return logs;
        }).subscribeOn(Schedulers.boundedElastic()));
    }

    // --- relais (graal-api → garde du pod) ---------------------------------------------------------

    String upstream(Tenant tenant, Endpoint endpoint) {
        return upstream(endpoint, this.namespaceUtils.getRunNamespace(tenant));
    }

    String upstream(Endpoint endpoint, String namespace) {
        return String.format(this.upstream, resourceName(endpoint.getId()), namespace);
    }

    /** Le namespace de l'infrastructure de l'endpoint (2026-10-26) ; absent (tests à la main) : celui des runs. */
    private RelayNamespaces relayNamespaces;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRelayNamespaces(RelayNamespaces relayNamespaces) {
        this.relayNamespaces = relayNamespaces;
    }

    private Mono<String> relayUpstream(Tenant tenant, Endpoint endpoint) {
        return this.relayNamespaces == null ? Mono.just(upstream(tenant, endpoint))
                : this.relayNamespaces.of(tenant, endpoint.getInfrastructureId()).map(n -> upstream(endpoint, n));
    }

    /**
     * Le chemin de MLServer selon la forme du corps : protocole V2 ({@code inputs} de tenseurs nommés,
     * {@code name}/{@code shape}/{@code datatype}) vers {@code /v2/models/model/infer} ; sinon la forme de
     * MLflow ({@code dataframe_split}, {@code dataframe_records}, {@code instances}, {@code inputs} libres)
     * vers {@code /invocations}.
     */
    static String inferencePath(JsonNode inputs) {
        JsonNode tensors = inputs == null ? null : inputs.get("inputs");
        if (tensors != null && tensors.isArray() && !tensors.isEmpty() && tensors.get(0).isObject()
                && tensors.get(0).has("datatype") && tensors.get(0).has("shape")) {
            return "/v2/models/model/infer";
        }
        return "/invocations";
    }

    /** Le chemin de la métadonnée du modèle, selon le serveur. */
    static String metadataPath(String server) {
        return switch (server) {
            case TFSERVING -> "/v1/models/" + MODEL_NAME + "/metadata";
            // L'API de gestion (description du modèle et de ses workers), par la seule route que le garde lui ouvre.
            case TORCHSERVE -> "/models/" + MODEL_NAME;
            default -> "/v2/models/" + MODEL_NAME;
        };
    }

    /** Le chemin d'inférence, selon le serveur (et, pour MLServer, selon la forme du corps). */
    static String inferencePath(String server, JsonNode inputs) {
        return switch (server) {
            case TFSERVING -> "/v1/models/" + MODEL_NAME + ":predict";
            case TORCHSERVE -> "/predictions/" + MODEL_NAME;
            default -> inferencePath(inputs);
        };
    }

    /**
     * Le corps envoyé au serveur. MLServer et TorchServe le reçoivent tel quel (TorchServe le passe au
     * handler de l'archive {@code .mar}, qui en décide). TF Serving n'accepte que son API REST
     * ({@code instances} en lignes, {@code inputs} en colonnes) : les formes de MLflow et le protocole V2,
     * qu'envoient la console et l'outil MCP, sont traduites ({@link #toTfServing}).
     */
    JsonNode inferenceBody(String server, JsonNode inputs) {
        return TFSERVING.equals(server) ? toTfServing(inputs) : inputs;
    }

    /**
     * Vers l'API REST de TF Serving ({@code /v1/models/<nom>:predict}) :
     * <ul>
     *   <li>{@code instances}, ou {@code inputs} hors protocole V2 : déjà sa forme, inchangé ;</li>
     *   <li>tenseurs V2 ({@code inputs} de {@code name}/{@code shape}/{@code datatype}/{@code data}) : forme en
     *       colonnes, {@code {"inputs": {<nom>: <data remise à la forme shape>}}} ;</li>
     *   <li>{@code dataframe_split} / {@code dataframe_records} de MLflow : forme en lignes, {@code instances} —
     *       une valeur par ligne s'il n'y a qu'une colonne (modèle à une entrée), sinon un objet par ligne
     *       (entrées nommées comme les colonnes) ;</li>
     *   <li>{@code signature_name} est gardé ; toute autre forme part telle quelle (TF Serving répond 400,
     *       rendu en 400 {@code ENDPOINT_INFERENCE_INVALID}).</li>
     * </ul>
     */
    JsonNode toTfServing(JsonNode inputs) {
        if (inputs == null || !inputs.isObject() || inputs.has("instances")) {
            return inputs;
        }
        ObjectNode out = this.json.createObjectNode();
        if (inputs.has("signature_name")) {
            out.set("signature_name", inputs.get("signature_name"));
        }
        if (inputs.has("inputs")) {
            if (!"/v2/models/model/infer".equals(inferencePath(inputs))) {
                return inputs;
            }
            ObjectNode named = this.json.createObjectNode();
            for (JsonNode tensor : inputs.get("inputs")) {
                JsonNode name = tensor.get("name");
                if (name == null || !name.isString()) {
                    return inputs;
                }
                named.set(name.asString(), reshape(tensor.get("data"), tensor.get("shape")));
            }
            out.set("inputs", named);
            return out;
        }
        ArrayNode instances = this.json.createArrayNode();
        if (inputs.has("dataframe_split")) {
            JsonNode columns = inputs.get("dataframe_split").get("columns");
            JsonNode data = inputs.get("dataframe_split").get("data");
            if (columns == null || !columns.isArray() || data == null || !data.isArray()) {
                return inputs;
            }
            for (JsonNode row : data) {
                if (!row.isArray()) {
                    return inputs;
                }
                if (columns.size() == 1 && row.size() == 1) {
                    instances.add(row.get(0));
                    continue;
                }
                ObjectNode named = this.json.createObjectNode();
                for (int i = 0; i < columns.size() && i < row.size(); i++) {
                    named.set(columns.get(i).asString(), row.get(i));
                }
                instances.add(named);
            }
        } else if (inputs.has("dataframe_records") && inputs.get("dataframe_records").isArray()) {
            for (JsonNode record : inputs.get("dataframe_records")) {
                instances.add(record.isObject() && record.size() == 1 ? record.properties().iterator().next().getValue() : record);
            }
        } else {
            return inputs;
        }
        out.set("instances", instances);
        return out;
    }

    /**
     * Une donnée V2 à plat remise à la forme {@code shape} (listes imbriquées) ; inchangée si elle est déjà
     * imbriquée, si la forme n'a qu'une dimension ou si elle ne colle pas au nombre de valeurs.
     */
    JsonNode reshape(JsonNode data, JsonNode shape) {
        if (data == null || !data.isArray() || shape == null || !shape.isArray() || shape.size() <= 1
                || (!data.isEmpty() && data.get(0).isArray())) {
            return data;
        }
        int[] dimensions = new int[shape.size()];
        long total = 1;
        for (int i = 0; i < dimensions.length; i++) {
            JsonNode dimension = shape.get(i);
            if (!dimension.isIntegralNumber() || dimension.asLong() < 0 || dimension.asLong() > data.size()) {
                return data;
            }
            dimensions[i] = dimension.asInt();
            total *= dimensions[i];
        }
        return total == data.size() ? nest(data, dimensions, 0, 0) : data;
    }

    private JsonNode nest(JsonNode data, int[] dimensions, int depth, int offset) {
        ArrayNode level = this.json.createArrayNode();
        if (depth == dimensions.length - 1) {
            for (int i = 0; i < dimensions[depth]; i++) {
                level.add(data.get(offset + i));
            }
            return level;
        }
        int stride = 1;
        for (int i = depth + 1; i < dimensions.length; i++) {
            stride *= dimensions[i];
        }
        for (int i = 0; i < dimensions[depth]; i++) {
            level.add(nest(data, dimensions, depth + 1, offset + i * stride));
        }
        return level;
    }

    /**
     * La réponse du serveur, rendue comme un objet JSON (le contrat de {@code callProxyInfer}). Un handler
     * TorchServe rend ce qu'il veut (un nombre, une liste, du texte) : ce qui n'est pas un objet est rangé
     * sous {@code predictions}, la clé de MLflow et de TF Serving.
     */
    JsonNode answer(String server, String text) {
        if (text.isBlank()) {
            return this.json.createObjectNode();
        }
        if (!TORCHSERVE.equals(server)) {
            return this.json.readTree(text);
        }
        JsonNode node;
        try {
            node = this.json.readTree(text);
        } catch (RuntimeException notJson) {
            node = this.json.getNodeFactory().stringNode(text);
        }
        if (node != null && node.isObject()) {
            return node;
        }
        ObjectNode wrapped = this.json.createObjectNode();
        wrapped.set("predictions", node == null ? this.json.getNodeFactory().stringNode(text) : node);
        return wrapped;
    }

    @Override
    public Mono<JsonNode> metadata(Tenant tenant, Project project, Endpoint endpoint) {
        return Mono.defer(() -> {
            String server = server(endpoint.getType());
            return relay(tenant, endpoint, server, metadataPath(server), null);
        });
    }

    @Override
    public Mono<JsonNode> infer(Tenant tenant, Project project, Endpoint endpoint, JsonNode inputs) {
        return Mono.defer(() -> {
            String server = server(endpoint.getType());
            return relay(tenant, endpoint, server, inferencePath(server, inputs), inferenceBody(server, inputs));
        });
    }

    private Mono<JsonNode> relay(Tenant tenant, Endpoint endpoint, String server, String path, JsonNode body) {
        return relayUpstream(tenant, endpoint).flatMap(base -> send(tenant, endpoint, server, base + path, body));
    }

    private Mono<JsonNode> send(Tenant tenant, Endpoint endpoint, String server, String url, JsonNode body) {
        String key = this.endpointKeys.derive(EndpointKeys.Purpose.SERVE, tenant.getId(), endpoint.getId());
        WebClient.RequestBodySpec spec = this.client.method(body == null ? org.springframework.http.HttpMethod.GET : org.springframework.http.HttpMethod.POST)
                .uri(url)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + key)
                .accept(MediaType.APPLICATION_JSON);
        WebClient.RequestHeadersSpec<?> request = body == null ? spec
                : spec.contentType(MediaType.APPLICATION_JSON).bodyValue(this.json.writeValueAsString(body));
        return request.exchangeToMono(response -> response.bodyToMono(String.class).defaultIfEmpty("")
                        .flatMap(text -> {
                            if (response.statusCode().is2xxSuccessful()) {
                                return Mono.just(answer(server, text));
                            }
                            if (response.statusCode().is4xxClientError() && response.statusCode().value() != 401) {
                                // L'erreur du modèle (entrée mal formée…) : rendue telle quelle, en 400.
                                return Mono.error(StandardErrorCodes.ENDPOINT_INFERENCE_INVALID.wrapAsException(
                                        StringUtils.abbreviate(text.replaceAll("\\s+", " "), 500)));
                            }
                            log.warn("Endpoint {} : le serveur de modèle a répondu {}", endpoint.getId(), response.statusCode().value());
                            return Mono.error(new graal.systems.core.ServiceUnavailableException("endpoint " + endpoint.getId()));
                        }))
                // Pod pas encore prêt, ou arrêté : 503, à réessayer (pas une erreur de l'appelant).
                .onErrorMap(WebClientRequestException.class, e -> new graal.systems.core.ServiceUnavailableException("endpoint " + endpoint.getId()));
    }
}

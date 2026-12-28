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
import graal.systems.system.Infrastructure;
import graal.systems.system.InstanceType;
import graal.systems.system.LogEntry;
import graal.systems.system.PagedLogs;
import graal.systems.system.Project;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.EndpointSchedulerAdapter;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodSpec;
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
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Model serving (F7.4, ADR 0063): an endpoint = one NetworkPolicy, one Deployment and one Service
 * in {@code graal-run}, created by graal-api — neither CRD (KServe excluded by ADR 0018), nor Secret, nor
 * ServiceAccount, nor Ingress.
 *
 * <ul>
 *   <li><strong>Pod</strong> ({@code endpoint.deployment.yaml.ftl}): init {@code fetch-model} (the archive of
 *       the registry version, by graal-api), {@code server} (MLServer, MLflow runtime, on 127.0.0.1),
 *       {@code guard} (Envoy, only port, admits only the credential derived by graal-api);</li>
 *   <li><strong>Replicas</strong>: {@code endpoint.replicas} (1 at creation); starting, stopping,
 *       scaling = {@code patch} of {@code spec.replicas} (the Role does not grant
 *       {@code deployments/scale});</li>
 *   <li><strong>Call</strong>: graal-api relays to {@code http://<name>.<namespace>.svc:8443} with
 *       the derived credential; the permission is checked beforehand, by {@code EndpointManager}.</li>
 * </ul>
 *
 * <p>Served types, and their server ({@code server} container, always reached on 127.0.0.1:8080 by the
 * guard):</p>
 * <ul>
 *   <li>{@code mlflow}, and {@code sklearn}/{@code xgboost}/{@code lightgbm} when the model comes from the
 *   MLflow
 *       registry: <strong>MLServer</strong> (MLflow runtime);</li>
 *   <li>{@code tfserving}: <strong>TF Serving</strong> ({@code runtime-images/tfserving}) — the version's
 *   archive
 *       must contain a SavedModel ({@code saved_model.pb}), served under the name {@code model};</li>
 *   <li>{@code torchserve}: <strong>TorchServe</strong> ({@code runtime-images/torchserve}) — the archive must
 *       contain a {@code .mar} archive (torch-model-archiver), served under the name {@code model}.</li>
 * </ul>
 * <p>Legacy served the last two through KServe; here, same envelope as MLServer (Deployment, Service,
 * guard, relay). The other types answer 501 {@code endpoints/<type>}.</p>
 */
@Slf4j
@Service
public class KubernetesEndpointSchedulerAdapter implements EndpointSchedulerAdapter {

    public static final String MLSERVER = "mlserver";
    public static final String TFSERVING = "tfserving";
    public static final String TORCHSERVE = "torchserve";
    public static final String GUARD = "unit-guard";
    /** The types served by MLServer (MLflow runtime). */
    public static final Set<String> MLSERVER_TYPES = Set.of("mlflow", "sklearn", "xgboost", "lightgbm");
    public static final Set<String> SERVED_TYPES = Set.of("mlflow", "sklearn", "xgboost", "lightgbm", TFSERVING, TORCHSERVE);
    /** The name under which each server exposes the endpoint's model. */
    static final String MODEL_NAME = "model";
    static final int GUARD_PORT = 8443;
    static final int MAX_REPLICAS = 10;
    /** How many times the relay goes through the keys of the endpoint while the vault root rotates. */
    static final int KEY_ROUNDS = 3;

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
     * Inference server of an endpoint, reached by graal-api: instrumented client (client span,
     * traceparent). Optional (tests built by hand).
     */
    @Autowired(required = false)
    public void setObservationRegistry(io.micrometer.observation.ObservationRegistry observationRegistry) {
        this.client = graal.systems.core.metrics.InternalClients.instrument(this.client.mutate(), observationRegistry, "endpoint").build();
    }

    /** The name of the Deployment and Service: a letter first (DNS-1035). */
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
     * The server of an endpoint type, which is also the name of the key of its image
     * ({@code graal.runtime.images.<server>}); 501 {@code endpoints/<type>} for a type that is not served.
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
     * The type and the images BEFORE any cluster object: an endpoint that cannot be served answers 501.
     * The MLServer image is required for all types: it carries the {@code fetch-model} init (Python), which
     * the TF Serving image does not have.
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

    /** The URL of the endpoint's model as the {@code fetch-model} init reaches it. */
    String modelUrl(Tenant tenant, Endpoint endpoint) {
        String base = this.apiInternalUrl.isEmpty() ? internalUrlOf(tenant) : this.apiInternalUrl;
        return base + "/serving/" + tenant.getId() + "/" + endpoint.getId() + "/model.zip";
    }

    /** The Envoy configuration of the guard of an MLServer endpoint. */
    static String guardConfig(String serveKey) {
        return guardConfig(serveKey, MLSERVER);
    }

    /**
     * The guard's Envoy configuration, in JSON (accepted by {@code --config-yaml}): a single admitted header,
     * relayed to the server on 127.0.0.1:8080. For TorchServe, one more route, and only one: exact {@code GET}
     * of {@code /models/model} to its management API (127.0.0.1:8081), which describes the model — the
     * relayed metadata; nothing else of the management API (workers, removal) is reachable.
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
        // The run NetworkPolicy selects its pods by `run.id`: for an endpoint, its id. Ingress: graal-api's pods.
        root.put("run", Map.of("id", endpoint.getId()));
        root.put("ingressPodLabels", this.runNetworkPolicies.platformApiLabels());
        if (this.runTelemetry != null) {
            // F9.8: the inference server receives OTEL_* (name graal-endpoint, identifiers as attributes).
            Map<String, String> ids = new java.util.LinkedHashMap<>();
            ids.put("graal.tenant.id", tenant.getId());
            ids.put("graal.project.id", project == null ? null : project.getId());
            ids.put("graal.endpoint.id", endpoint.getId());
            root.put("otel", this.runTelemetry.env("graal-endpoint", ids));
        }
        return root;
    }

    /** F9.8 (ADR 0053): the server's OTEL_* variables. Absent (tests built by hand): the template default. */
    @Autowired(required = false)
    private RunTelemetry runTelemetry;

    /**
     * The target where to DEPLOY: {@link #target}, plus the refusal of served workloads (review of 2026-10-24,
     * {@link RelayedWorkloads}).
     */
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
        return target(endpoint, this.infrastructureManagerInputPort.findInfrastructureById(tenant, endpoint.getInfrastructureId()));
    }

    /** {@link #target} for what reads the endpoint or stops it. */
    private Mono<KubernetesTarget> targetInUse(Tenant tenant, Endpoint endpoint) {
        return target(endpoint, InfrastructureInUse.find(this.infrastructureManagerInputPort, tenant, endpoint.getInfrastructureId()));
    }

    private static Mono<KubernetesTarget> target(Endpoint endpoint, Mono<Infrastructure> where) {
        return where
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
        Map<String, String> outdated = outdatedKeys(tenant, endpoint);
        return (replicas == 0 ? targetInUse(tenant, endpoint) : target(tenant, endpoint))
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
                    String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                    // `replicas` by patch, not `scale()`: the deployments/scale subresource is not granted.
                    return kubernetesClient.apps().deployments().inNamespace(namespace).withLabels(labels(tenant, endpoint))
                            .resources()
                            .map(d -> d.edit(deployment -> {
                                deployment.getSpec().setReplicas(replicas);
                                renewKeys(deployment, outdated);
                                return deployment;
                            }))
                            // `.toList().size()`, NOT `.count()`: on a stream of known size, Stream.count() skips the
                            // `map` — the `replicas` PATCH NEVER went out (noted on 2026-10-19 with the managed streams).
                            .toList().size();
                }).subscribeOn(Schedulers.boundedElastic()))
                .map(Integer::longValue)
                .flatMap(count -> count == 0
                        ? Mono.error(StandardErrorCodes.ENDPOINT_NOT_FOUND.wrapAsException(endpoint.getId()))
                        : Mono.just(count));
    }

    /** Each credential a previous root derives for this endpoint, with the current one. Empty outside a rotation. */
    private Map<String, String> outdatedKeys(Tenant tenant, Endpoint endpoint) {
        Map<String, String> outdated = new LinkedHashMap<>();
        if (this.endpointKeys.rotating()) {
            for (EndpointKeys.Purpose purpose : EndpointKeys.Purpose.values()) {
                String current = this.endpointKeys.derive(purpose, tenant.getId(), endpoint.getId());
                this.endpointKeys.previous(purpose, tenant.getId(), endpoint.getId()).forEach(old -> outdated.put(old, current));
            }
        }
        return outdated;
    }

    /**
     * Replaces the outdated credentials in the pod template, and nothing else: the MODEL one in the environment of
     * {@code fetch-model}, the SERVE one in the guard's configuration.
     */
    static void renewKeys(Deployment deployment, Map<String, String> outdated) {
        PodSpec pod = deployment.getSpec().getTemplate().getSpec();
        containers(pod).forEach(container -> {
            container.getEnv().stream().filter(env -> env.getValue() != null && outdated.containsKey(env.getValue()))
                    .forEach(env -> env.setValue(outdated.get(env.getValue())));
            container.setArgs(container.getArgs().stream().map(arg -> {
                for (Map.Entry<String, String> key : outdated.entrySet()) {
                    arg = arg.replace(key.getKey(), key.getValue());
                }
                return arg;
            }).toList());
        });
    }

    private static boolean holds(PodSpec pod, Set<String> keys) {
        return containers(pod).anyMatch(container ->
                container.getEnv().stream().anyMatch(env -> env.getValue() != null && keys.contains(env.getValue()))
                        || container.getArgs().stream().anyMatch(arg -> keys.stream().anyMatch(arg::contains)));
    }

    private static Stream<Container> containers(PodSpec pod) {
        return Stream.concat(pod.getInitContainers().stream(), pod.getContainers().stream());
    }

    /**
     * Read in the cluster, not remembered: the Deployment and the pods that may still answer say which root they
     * were written with.
     */
    @Override
    public Mono<Boolean> dependsOnPreviousRoot(Tenant tenant, Endpoint endpoint, boolean renew) {
        Map<String, String> outdated = outdatedKeys(tenant, endpoint);
        if (outdated.isEmpty()) {
            return Mono.just(false);
        }
        return target(tenant, endpoint).flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
            String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
            var deployments = kubernetesClient.apps().deployments().inNamespace(namespace).withLabels(labels(tenant, endpoint));
            if (renew) {
                deployments.resources()
                        .filter(d -> holds(d.get().getSpec().getTemplate().getSpec(), outdated.keySet()))
                        .forEach(d -> d.edit(deployment -> {
                            renewKeys(deployment, outdated);
                            return deployment;
                        }));
            }
            return deployments.list().getItems().stream()
                    .anyMatch(d -> holds(d.getSpec().getTemplate().getSpec(), outdated.keySet()))
                    || kubernetesClient.pods().inNamespace(namespace).withLabels(labels(tenant, endpoint)).list().getItems().stream()
                    .anyMatch(p -> mayAnswer(p) && holds(p.getSpec(), outdated.keySet()));
        }).subscribeOn(Schedulers.boundedElastic()));
    }

    /** Not a pod being deleted, nor one that ended: an evicted pod stays listed for a long time. */
    private static boolean mayAnswer(Pod pod) {
        String phase = pod.getStatus() == null ? null : pod.getStatus().getPhase();
        return pod.getMetadata().getDeletionTimestamp() == null && !"Failed".equals(phase) && !"Succeeded".equals(phase);
    }

    @Override
    public Mono<Void> start(Tenant tenant, Project project, Endpoint endpoint) {
        return scale(tenant, endpoint, Math.max(1, replicas(endpoint))).then();
    }

    @Override
    public Mono<Void> stop(Tenant tenant, Project project, Endpoint endpoint) {
        return scale(tenant, endpoint, 0).then();
    }

    /** A modification: only the replicas touch the cluster (the model of an endpoint does not change). */
    @Override
    public Mono<Void> update(Tenant tenant, Project project, Endpoint endpoint) {
        return scale(tenant, endpoint, replicas(endpoint)).then();
    }

    @Override
    public Mono<Void> delete(Tenant tenant, Project project, Endpoint endpoint) {
        if (endpoint.getInfrastructureId() == null) {
            return Mono.empty();
        }
        return InfrastructureInUse.find(this.infrastructureManagerInputPort, tenant, endpoint.getInfrastructureId())
                .flatMap(infrastructure -> infrastructure.getTarget() instanceof KubernetesTarget target
                        ? this.kubernetesClientFactory.usingKubeClientWhen(target, kubernetesClient ->
                        this.kubernetesUtils.deleteAllResourcesWithLabels(kubernetesClient, this.namespaceUtils.getRunNamespace(tenant, target), labels(tenant, endpoint)))
                        : Mono.empty())
                .then();
    }

    /**
     * {@code running} (at least one replica ready, all wanted ones ready), {@code starting},
     * {@code stopped} (0 wanted), {@code failed} (a container with an image failure or in a loop), {@code unknown}
     * (no Deployment: endpoint from before serving, or deleted by hand).
     */
    @Override
    public Mono<String> findStatus(Tenant tenant, Project project, Endpoint endpoint) {
        return targetInUse(tenant, endpoint).flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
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

    /** The last lines of {@code fetch-model} and {@code server} of each pod (no pagination: null cursor). */
    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, Project project, Endpoint endpoint, String cursor) {
        return targetInUse(tenant, endpoint).flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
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
                                // line without timestamp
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

    // --- relay (graal-api → pod guard) -------------------------------------------------------------

    String upstream(Tenant tenant, Endpoint endpoint) {
        return upstream(endpoint, this.namespaceUtils.getRunNamespace(tenant));
    }

    String upstream(Endpoint endpoint, String namespace) {
        return String.format(this.upstream, resourceName(endpoint.getId()), namespace);
    }

    /** The namespace of the endpoint's infrastructure (2026-10-26); absent (hand-built tests): that of the runs. */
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
     * The MLServer path according to the shape of the body: V2 protocol ({@code inputs} of named tensors,
     * {@code name}/{@code shape}/{@code datatype}) to {@code /v2/models/model/infer}; otherwise the MLflow
     * shape ({@code dataframe_split}, {@code dataframe_records}, {@code instances}, free {@code inputs})
     * to {@code /invocations}.
     */
    static String inferencePath(JsonNode inputs) {
        JsonNode tensors = inputs == null ? null : inputs.get("inputs");
        if (tensors != null && tensors.isArray() && !tensors.isEmpty() && tensors.get(0).isObject()
                && tensors.get(0).has("datatype") && tensors.get(0).has("shape")) {
            return "/v2/models/model/infer";
        }
        return "/invocations";
    }

    /** The path of the model metadata, depending on the server. */
    static String metadataPath(String server) {
        return switch (server) {
            case TFSERVING -> "/v1/models/" + MODEL_NAME + "/metadata";
            // The management API (description of the model and its workers), through the only route the guard opens to it.
            case TORCHSERVE -> "/models/" + MODEL_NAME;
            default -> "/v2/models/" + MODEL_NAME;
        };
    }

    /** The inference path, depending on the server (and, for MLServer, on the shape of the body). */
    static String inferencePath(String server, JsonNode inputs) {
        return switch (server) {
            case TFSERVING -> "/v1/models/" + MODEL_NAME + ":predict";
            case TORCHSERVE -> "/predictions/" + MODEL_NAME;
            default -> inferencePath(inputs);
        };
    }

    /**
     * The body sent to the server. MLServer and TorchServe receive it as is (TorchServe passes it to the
     * handler of the {@code .mar} archive, which decides). TF Serving only accepts its REST API
     * ({@code instances} as rows, {@code inputs} as columns): the MLflow shapes and the V2 protocol,
     * sent by the console and the MCP tool, are translated ({@link #toTfServing}).
     */
    JsonNode inferenceBody(String server, JsonNode inputs) {
        return TFSERVING.equals(server) ? toTfServing(inputs) : inputs;
    }

    /**
     * To the TF Serving REST API ({@code /v1/models/<name>:predict}):
     * <ul>
     *   <li>{@code instances}, or {@code inputs} outside the V2 protocol: already its shape, unchanged;</li>
     *   <li>V2 tensors ({@code inputs} of {@code name}/{@code shape}/{@code datatype}/{@code data}): columnar
     *       shape, {@code {"inputs": {<name>: <data reshaped to shape>}}};</li>
     *   <li>MLflow {@code dataframe_split} / {@code dataframe_records}: row shape, {@code instances} —
     *       one value per row if there is only one column (single-input model), otherwise one object per row
     *       (inputs named like the columns);</li>
     *   <li>{@code signature_name} is kept; any other shape goes as is (TF Serving answers 400,
     *       returned as 400 {@code ENDPOINT_INFERENCE_INVALID}).</li>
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
     * A flat V2 datum reshaped to {@code shape} (nested lists); unchanged if it is already
     * nested, if the shape has a single dimension or if it does not match the number of values.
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
     * The server's response, returned as a JSON object (the contract of {@code callProxyInfer}). A TorchServe
     * handler returns whatever it wants (a number, a list, text): what is not an object is put
     * under {@code predictions}, the key of MLflow and TF Serving.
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
        List<String> keys = new ArrayList<>();
        keys.add(this.endpointKeys.derive(EndpointKeys.Purpose.SERVE, tenant.getId(), endpoint.getId()));
        keys.addAll(this.endpointKeys.previous(EndpointKeys.Purpose.SERVE, tenant.getId(), endpoint.getId()));
        // While the pods are replaced, old and new ones answer behind the same Service and nothing says which one takes
        // a call: a second try may meet the other kind. Outside a rotation there is one key, tried once.
        List<String> tries = keys.size() == 1 ? keys : Collections.nCopies(KEY_ROUNDS, keys).stream().flatMap(List::stream).toList();
        return send(endpoint, server, url, body, tries);
    }

    /** A 401 is the guard's, before the model: the next key is tried. */
    private Mono<JsonNode> send(Endpoint endpoint, String server, String url, JsonNode body, List<String> keys) {
        String key = keys.getFirst();
        WebClient.RequestBodySpec spec = this.client.method(body == null ? org.springframework.http.HttpMethod.GET : org.springframework.http.HttpMethod.POST)
                .uri(url)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + key)
                .accept(MediaType.APPLICATION_JSON);
        WebClient.RequestHeadersSpec<?> request = body == null ? spec
                : spec.contentType(MediaType.APPLICATION_JSON).bodyValue(this.json.writeValueAsString(body));
        return request.exchangeToMono(response -> response.bodyToMono(String.class).defaultIfEmpty("")
                        .flatMap(text -> {
                            if (response.statusCode().value() == 401 && keys.size() > 1) {
                                return send(endpoint, server, url, body, keys.subList(1, keys.size()));
                            }
                            if (response.statusCode().is2xxSuccessful()) {
                                return Mono.just(answer(server, text));
                            }
                            if (response.statusCode().is4xxClientError() && response.statusCode().value() != 401) {
                                // The model's error (malformed input…): returned as is, as 400.
                                return Mono.error(StandardErrorCodes.ENDPOINT_INFERENCE_INVALID.wrapAsException(
                                        StringUtils.abbreviate(text.replaceAll("\\s+", " "), 500)));
                            }
                            log.warn("Endpoint {}: the model server answered {}", endpoint.getId(), response.statusCode().value());
                            return Mono.error(new graal.systems.core.ServiceUnavailableException("endpoint " + endpoint.getId()));
                        }))
                // Pod not ready yet, or stopped: 503, to be retried (not a caller error).
                .onErrorMap(WebClientRequestException.class, e -> new graal.systems.core.ServiceUnavailableException("endpoint " + endpoint.getId()));
    }
}

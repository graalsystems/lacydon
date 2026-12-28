package graal.systems.system.scheduler.k8s;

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

import graal.systems.common.FreemarkerRenderer;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.FirewallRule;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Secret;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Tenant;
import graal.systems.core.Utils;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.Infrastructure;
import graal.systems.system.InstanceType;
import graal.systems.system.KafkaOptions;
import graal.systems.system.ManagedStreamOptions;
import graal.systems.system.PagedLogs;
import graal.systems.system.PulsarOptions;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.Stream;
import graal.systems.system.adapter.StreamSchedulerAdapter;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import io.fabric8.kubernetes.api.model.DeletionPropagation;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.ByteBuffer;
import java.util.Optional;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The MANAGED streams (debts 53 and 57, settled on 2026-10-19): a Kafka or Pulsar stream = one run
 * NetworkPolicy, one Deployment of ONE replica and one ClusterIP Service in {@code graal-run}, on the
 * repository images ({@code runtime-images/kafka}, {@code runtime-images/pulsar}) pulled from Harbor through
 * {@code graal.runtime.images.kafka} / {@code .pulsar}.
 *
 * <ul>
 *   <li><strong>Kafka</strong>: a combined KRaft node (broker + controller), without ZooKeeper,
 *       {@code PLAINTEXT} on 9092, controller on 9093 (inside the pod only), advertised under the Service
 *       name;</li>
 *   <li><strong>Pulsar</strong>: {@code pulsar standalone} (broker, BookKeeper and metadata in the
 *       same process), binary on 6650, HTTP admin on 8080, advertised under the Service name.</li>
 * </ul>
 *
 * <p>Neither Secret (rule 9 of {@code backend/CLAUDE.md}: the image is in the PUBLIC project
 * {@code graal-runtime}, no pull secret; the engine has no authentication), nor ServiceAccount,
 * nor Ingress, nor ConfigMap, nor PVC (the {@code graal-scheduler} Role grants neither {@code
 * persistentvolumeclaims} nor {@code statefulsets}): the data lives in an {@code emptyDir} and <strong>does
 * not survive stopping</strong> the stream (replicas at 0) or moving the pod. Read-only root, PSA
 * restricted, resources capped at the LimitRange of {@code graal-run} (2 CPU, 4 Gi per container).</p>
 *
 * <p><strong>Who reaches the stream</strong>: the run NetworkPolicy ({@code network-policies-run.yaml.ftl})
 * opens INGRESS to graal-api's pods and to the run pods of the SAME tenant (labels {@code tenant_id}
 * and {@code graal.systems/run-id}, set by the templates, never by the user); a second
 * policy ({@code stream.network-policy-clients.yaml.ftl}) opens the EGRESS of those same pods to the
 * stream, on its ports only — without it, each run's policy (egress: its run, DNS, the
 * platform) would prevent them from reaching it. A stream has no project: the boundary is the tenant.</p>
 */
@Slf4j
@Service
public class KubernetesStreamSchedulerAdapter implements StreamSchedulerAdapter {

    /** Apache Kafka version of {@code runtime-images/kafka} (FROM apache/kafka). */
    public static final String KAFKA_VERSION = "4.3.2";
    /** Apache Pulsar version of {@code runtime-images/pulsar} (FROM apachepulsar/pulsar). */
    public static final String PULSAR_VERSION = "4.0.14";

    static final int KAFKA_PORT = 9092;
    static final int KAFKA_CONTROLLER_PORT = 9093;
    static final int PULSAR_PORT = 6650;
    static final int PULSAR_HTTP_PORT = 8080;

    /** Caps of the LimitRange of {@code graal-run} (host platform), per container. */
    static final double MAX_CPUS = 2.0;
    static final long MAX_MEMORY_MI = 4096;

    /** The keys the scheduler sets itself: the user's configuration does not replace them. */
    static final Set<String> RESERVED_KAFKA_KEYS = Set.of(
            "node.id", "process.roles", "listeners", "advertised.listeners", "controller.listener.names",
            "listener.security.protocol.map", "controller.quorum.voters", "controller.quorum.bootstrap.servers",
            "log.dirs", "log.dir", "metadata.log.dir", "inter.broker.listener.name", "broker.id",
            "offsets.topic.replication.factor", "transaction.state.log.replication.factor",
            "transaction.state.log.min.isr");
    /**
     * The variables read by the image scripts or the JVM, not {@code server.properties}: a user key
     * that would translate into one ({@code heap.opts} → {@code KAFKA_HEAP_OPTS}) is refused.
     */
    static final Set<String> RESERVED_KAFKA_ENV = Set.of(
            "KAFKA_HEAP_OPTS", "KAFKA_OPTS", "KAFKA_JMX_OPTS", "KAFKA_JMX_PORT", "KAFKA_JMX_HOSTNAME",
            "KAFKA_JVM_PERFORMANCE_OPTS", "KAFKA_GC_LOG_OPTS", "KAFKA_LOG4J_OPTS", "KAFKA_LOG4J_ROOT_LOGLEVEL",
            "KAFKA_LOG4J_LOGGERS", "KAFKA_TOOLS_LOG4J_LOGLEVEL", "KAFKA_VERSION", "KAFKA_DEBUG", "KAFKA_NODE_ID",
            "KAFKA_PROCESS_ROLES", "KAFKA_CLUSTER_ID");
    private static final Pattern CONF_KEY_DASHED = Pattern.compile("[a-z][a-z0-9-]*(\\.[a-z0-9-]+)*");
    static final int MAX_CONF_ENTRIES = 64;
    static final int MAX_CONF_VALUE = 1024;

    /** F9.8 (ADR 0053): OTEL_* variables of the stream pod. Absent (hand-built tests): the template default. */
    @Autowired(required = false)
    private RunTelemetry runTelemetry;

    private final KubernetesClientFactory kubernetesClientFactory;
    private final FreemarkerRenderer freemarkerRenderer;
    private final InfrastructureManagerInputPort infrastructureManagerInputPort;
    private final InstanceTypeManagerInputPort instanceTypeManagerInputPort;
    private final KubernetesUtils kubernetesUtils;
    private final NamespaceUtils namespaceUtils;
    private final RuntimeImageResolver runtimeImageResolver;
    private final RunNetworkPolicies runNetworkPolicies;
    private final String runnerServiceAccount;

    @Autowired
    public KubernetesStreamSchedulerAdapter(KubernetesClientFactory kubernetesClientFactory,
                                            FreemarkerRenderer freemarkerRenderer,
                                            InfrastructureManagerInputPort infrastructureManagerInputPort,
                                            InstanceTypeManagerInputPort instanceTypeManagerInputPort,
                                            KubernetesUtils kubernetesUtils,
                                            NamespaceUtils namespaceUtils,
                                            RuntimeImageResolver runtimeImageResolver,
                                            RunNetworkPolicies runNetworkPolicies,
                                            @Value("${graal.run.service-account:graal-runner}") String runnerServiceAccount) {
        this.kubernetesClientFactory = kubernetesClientFactory;
        this.freemarkerRenderer = freemarkerRenderer;
        this.infrastructureManagerInputPort = infrastructureManagerInputPort;
        this.instanceTypeManagerInputPort = instanceTypeManagerInputPort;
        this.kubernetesUtils = kubernetesUtils;
        this.namespaceUtils = namespaceUtils;
        this.runtimeImageResolver = runtimeImageResolver;
        this.runNetworkPolicies = runNetworkPolicies;
        this.runnerServiceAccount = runnerServiceAccount;
    }

    // --- the model --------------------------------------------------------------------------------

    /** The engine of a managed stream, which is also the key of its image ({@code graal.runtime.images.<engine>}). */
    static String engine(Stream stream) {
        if (stream.getOptions() instanceof KafkaOptions) {
            return RuntimeImageResolver.KAFKA;
        }
        if (stream.getOptions() instanceof PulsarOptions) {
            return RuntimeImageResolver.PULSAR;
        }
        throw StandardErrorCodes.STREAM_INVALID.wrapAsException("unsupported type "
                + (stream.getOptions() == null ? null : stream.getOptions().getClass().getSimpleName()));
    }

    /** The name of the Deployment and Service: a letter first (DNS-1035), 43 characters. */
    static String resourceName(String streamId) {
        return "st-" + Utils.sig40(streamId);
    }

    static Map<String, String> labels(Tenant tenant, Stream stream) {
        Map<String, String> labels = new HashMap<>();
        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
        labels.put(KubernetesUtils.STREAM_ID, stream.getId());
        return labels;
    }

    /** The ports the stream exposes: those of the Service, and the only ones the egress of the tenant's runs reaches. */
    static List<Integer> ports(String engine) {
        return RuntimeImageResolver.KAFKA.equals(engine) ? List.of(KAFKA_PORT) : List.of(PULSAR_PORT, PULSAR_HTTP_PORT);
    }

    /** The bootstrap address as a {@code graal-run} pod resolves it. */
    static String address(String engine, String name, String namespace) {
        String host = name + "." + namespace + ".svc";
        return RuntimeImageResolver.KAFKA.equals(engine) ? host + ":" + KAFKA_PORT : "pulsar://" + host + ":" + PULSAR_PORT;
    }

    /** The broker's instance type: {@code broker_instance_type}, failing that {@code instance_type}. */
    static String instanceTypeOf(Stream stream) {
        ManagedStreamOptions options = (ManagedStreamOptions) stream.getOptions();
        String broker = options instanceof KafkaOptions k ? k.getBrokerInstanceType()
                : options instanceof PulsarOptions p ? p.getBrokerInstanceType() : null;
        return StringUtils.isNotBlank(broker) ? broker.trim() : StringUtils.trimToNull(options.getInstanceType());
    }

    /** The cores, capped at the LimitRange; in Kubernetes format ({@code 2}, {@code 500m}). */
    static String cpu(InstanceType type) {
        double cpus = Math.min(MAX_CPUS, type.getCpus() <= 0 ? 1.0 : type.getCpus());
        long milli = Math.max(100, Math.round(cpus * 1000));
        return milli % 1000 == 0 ? Long.toString(milli / 1000) : milli + "m";
    }

    /**
     * The floor of an engine. Measured on dev on 2026-10-19: a standalone Pulsar on the D0 instance
     * (250m / 512M) stayed `starting` after 8 min; a KRaft Kafka did start there. Pulsar: 1 CPU / 3072 Mi;
     * Kafka: 500m / 1024 Mi. Always under the LimitRange (2 CPU / 4096 Mi).
     */
    static long floorMemoryMi(String engine) {
        return RuntimeImageResolver.PULSAR.equals(engine) ? 3072 : RuntimeImageResolver.KAFKA.equals(engine) ? 1024 : 0;
    }

    static double floorCpus(String engine) {
        return RuntimeImageResolver.PULSAR.equals(engine) ? 1.0 : RuntimeImageResolver.KAFKA.equals(engine) ? 0.5 : 0;
    }

    /** The cores of the instance type raised to the engine's floor, capped at the LimitRange. */
    static String cpu(InstanceType type, String engine) {
        InstanceType floored = new InstanceType();
        floored.setCpus(Math.max(type.getCpus() <= 0 ? 1.0 : type.getCpus(), floorCpus(engine)));
        return cpu(floored);
    }

    /** The memory in Mi, capped at the LimitRange. */
    static long memoryMi(InstanceType type) {
        long mi = type.getMemory() == null ? 1024 : type.getMemory().toMegabytes();
        return Math.max(512, Math.min(MAX_MEMORY_MI, mi));
    }

    /**
     * The KRaft cluster identifier: the 16 bytes of the stream's UUID in unpadded URL base64
     * (22 characters, the form of {@code kafka-storage random-uuid}). Stable: a container restart
     * re-reads its already formatted directory.
     */
    static String kafkaClusterId(String streamId) {
        UUID uuid;
        try {
            uuid = UUID.fromString(streamId);
        } catch (IllegalArgumentException e) {
            uuid = UUID.nameUUIDFromBytes(streamId.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        ByteBuffer buffer = ByteBuffer.allocate(16);
        buffer.putLong(uuid.getMostSignificantBits()).putLong(uuid.getLeastSignificantBits());
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buffer.array());
    }

    /**
     * The user's Kafka configuration ({@code options.conf}) as {@code KAFKA_*} variables read by
     * the upstream image scripts ({@code log.retention.hours} → {@code KAFKA_LOG_RETENTION_HOURS},
     * {@code -} → {@code __}). Key outside the grammar, reserved key (listeners, roles, quorum, directories,
     * replication), value too long or too many entries: 400 {@code STREAM_INVALID}, before any object.
     * Values are rendered through {@code ?json_string}: none injects YAML.
     */
    static List<Map<String, String>> kafkaConf(Map<String, String> conf) {
        List<Map<String, String>> env = new ArrayList<>();
        if (conf == null || conf.isEmpty()) {
            return env;
        }
        if (conf.size() > MAX_CONF_ENTRIES) {
            throw StandardErrorCodes.STREAM_INVALID.wrapAsException("conf: at most " + MAX_CONF_ENTRIES + " entries");
        }
        new java.util.TreeMap<>(conf).forEach((key, value) -> {
            String k = key == null ? "" : key.trim();
            if (!CONF_KEY_DASHED.matcher(k).matches()) {
                throw StandardErrorCodes.STREAM_INVALID.wrapAsException("conf: invalid key " + StringUtils.abbreviate(k, 64));
            }
            if (RESERVED_KAFKA_KEYS.contains(k)) {
                throw StandardErrorCodes.STREAM_INVALID.wrapAsException("conf: " + k + " is set by the platform");
            }
            if (value == null || value.length() > MAX_CONF_VALUE) {
                throw StandardErrorCodes.STREAM_INVALID.wrapAsException("conf: invalid value for " + k);
            }
            String name = "KAFKA_" + k.replace("-", "__").replace('.', '_').toUpperCase(Locale.ROOT);
            if (RESERVED_KAFKA_ENV.contains(name)) {
                throw StandardErrorCodes.STREAM_INVALID.wrapAsException("conf: " + k + " is set by the platform");
            }
            env.add(Map.of("name", name, "value", value));
        });
        return env;
    }

    /**
     * Pulsar standalone reads {@code conf/standalone.conf}, which the read-only root and
     * {@code graal-pulsar-start} freeze: no user configuration is applied. Rather than
     * being silently ignored, a non-empty {@code conf} is refused.
     */
    static void pulsarConf(Map<String, String> conf) {
        if (conf != null && !conf.isEmpty()) {
            throw StandardErrorCodes.STREAM_INVALID.wrapAsException("conf is not supported for a managed pulsar stream");
        }
    }

    Map<String, Object> model(Tenant tenant, Stream stream, InstanceType instanceType, String namespace) {
        String engine = engine(stream);
        String name = resourceName(stream.getId());
        long memoryMi = Math.min(MAX_MEMORY_MI, Math.max(memoryMi(instanceType), floorMemoryMi(engine)));
        Map<String, Object> root = new HashMap<>();
        root.put("tenant", tenant);
        root.put("stream", stream);
        root.put("engine", engine);
        root.put("name", name);
        root.put("namespace", namespace);
        root.put("image", this.runtimeImageResolver.require(engine));
        root.put("instanceType", instanceType.getId());
        root.put("cpu", cpu(instanceType, engine));
        root.put("memoryMi", memoryMi);
        root.put("runnerServiceAccount", this.runnerServiceAccount);
        root.put("advertisedHost", name + "." + namespace + ".svc");
        root.put("ports", ports(engine));
        if (RuntimeImageResolver.KAFKA.equals(engine)) {
            root.put("clusterId", kafkaClusterId(stream.getId()));
            // JVM heap: half of the container (the rest: page cache, network buffers, JIT).
            root.put("heapMi", memoryMi / 2);
            root.put("kafkaConf", kafkaConf(((KafkaOptions) stream.getOptions()).getConf()));
        } else {
            pulsarConf(((PulsarOptions) stream.getOptions()).getConf());
            // Standalone: heap and direct memory (BookKeeper, broker) at 35% each; the upstream default
            // (-Xmx2g, MaxDirectMemorySize=4g) alone exceeds the LimitRange.
            root.put("heapMi", memoryMi * 35 / 100);
            root.put("directMi", memoryMi * 35 / 100);
        }
        // The run NetworkPolicy selects its pods by `run.id`: for a stream, its id. Ingress: graal-api
        // (platform namespace + labels of its pods) and the runs of the SAME tenant.
        root.put("run", Map.of("id", stream.getId()));
        root.put("ingressPodLabels", this.runNetworkPolicies.platformApiLabels());
        root.put("ingressTenantRuns", tenant.getId());
        if (this.runTelemetry != null) {
            // F9.8: the stream pod receives OTEL_* (name graal-stream, identifiers as attributes).
            Map<String, String> ids = new java.util.LinkedHashMap<>();
            ids.put("graal.tenant.id", tenant.getId());
            ids.put("graal.stream.id", stream.getId());
            root.put("otel", this.runTelemetry.env("graal-stream", ids));
        }
        return root;
    }

    // --- the port ----------------------------------------------------------------------------------

    @Override
    public Mono<Void> prepare(Tenant tenant, Stream stream) {
        String engine;
        try {
            engine = engine(stream);
            this.runtimeImageResolver.require(engine);
            if (stream.getOptions() instanceof KafkaOptions k) {
                kafkaConf(k.getConf());
            } else {
                pulsarConf(((PulsarOptions) stream.getOptions()).getConf());
            }
        } catch (RuntimeException e) {
            return Mono.error(e);
        }
        String instanceType = instanceTypeOf(stream);
        if (instanceType == null) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("broker_instance_type"));
        }
        return this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(InstanceType::getId)
                .flatMap(types -> {
                    if (!types.containsKey(instanceType)) {
                        return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                                "broker_instance_type", "a known instance type", instanceType));
                    }
                    stream.setVersion(RuntimeImageResolver.KAFKA.equals(engine) ? KAFKA_VERSION : PULSAR_VERSION);
                    return Mono.<Void>empty();
                });
    }

    @Override
    public String address(Tenant tenant, Stream stream) {
        if (!(stream.getOptions() instanceof KafkaOptions) && !(stream.getOptions() instanceof PulsarOptions)) {
            return null;
        }
        return address(engine(stream), resourceName(stream.getId()), this.namespaceUtils.getRunNamespace(tenant));
    }

    /** The namespace of the stream's infrastructure (2026-10-26); absent (hand-built tests): that of the runs. */
    private RelayNamespaces relayNamespaces;

    @Autowired(required = false)
    public void setRelayNamespaces(RelayNamespaces relayNamespaces) {
        this.relayNamespaces = relayNamespaces;
    }

    @Override
    public Mono<String> relayAddress(Tenant tenant, Stream stream) {
        if (this.relayNamespaces == null || address(tenant, stream) == null) {
            return Mono.justOrEmpty(address(tenant, stream));
        }
        return this.relayNamespaces.of(tenant, stream.getInfrastructureId())
                .map(namespace -> address(engine(stream), resourceName(stream.getId()), namespace));
    }

    /**
     * The target where to DEPLOY: {@link #target}, plus the refusal of served workloads (review of 2026-10-24,
     * {@link RelayedWorkloads}).
     */
    private Mono<KubernetesTarget> deployableTarget(Tenant tenant, Stream stream) {
        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, stream.getInfrastructureId())
                .switchIfEmpty(Mono.error(StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.wrapAsException(stream.getInfrastructureId())))
                .flatMap(infrastructure -> {
                    Optional<graal.systems.core.InternalException> refused = RelayedWorkloads.refusal(tenant, infrastructure, this.namespaceUtils, "stream");
                    if (refused.isPresent()) {
                        return Mono.error(refused.get());
                    }
                    return infrastructure.getTarget() instanceof KubernetesTarget target
                            ? Mono.just(target)
                            : Mono.error(StandardErrorCodes.INFRASTRUCTURE_CONFIGURATION_ERROR.wrapAsException());
                });
    }

    private Mono<KubernetesTarget> target(Tenant tenant, Stream stream) {
        return target(stream, this.infrastructureManagerInputPort.findInfrastructureById(tenant, stream.getInfrastructureId()));
    }

    /** {@link #target} for what reads the stream or stops it. */
    private Mono<KubernetesTarget> targetInUse(Tenant tenant, Stream stream) {
        return target(stream, InfrastructureInUse.find(this.infrastructureManagerInputPort, tenant, stream.getInfrastructureId()));
    }

    private static Mono<KubernetesTarget> target(Stream stream, Mono<Infrastructure> where) {
        return where
                .switchIfEmpty(Mono.error(StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.wrapAsException(stream.getInfrastructureId())))
                .flatMap(infrastructure -> infrastructure.getTarget() instanceof KubernetesTarget target
                        ? Mono.just(target)
                        : Mono.error(StandardErrorCodes.INFRASTRUCTURE_CONFIGURATION_ERROR.wrapAsException()));
    }

    /**
     * {@code adminPassword} and {@code rules} are ignored: the engine has no authentication, and the stream's egress is that
     * of the run.
     */
    @Override
    public Mono<Stream> create(Tenant tenant, Stream stream, Secret adminPassword, List<FirewallRule> rules) {
        return prepare(tenant, stream)
                .then(Mono.defer(() -> Mono.zip(deployableTarget(tenant, stream),
                        this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(InstanceType::getId))))
                .flatMap(t2 -> this.kubernetesClientFactory.usingKubeClient(t2.getT1(), kubernetesClient -> {
                    String namespace = this.namespaceUtils.getRunNamespace(tenant, t2.getT1());
                    Map<String, Object> root = model(tenant, stream, t2.getT2().get(instanceTypeOf(stream)), namespace);
                    deploy(kubernetesClient, namespace, root, tenant, stream);
                    return stream;
                }).subscribeOn(Schedulers.boundedElastic()));
    }

    /**
     * Run NetworkPolicy (bootstrap, Deployment, owned policy), Service, then the egress policy of the
     * tenant's runs, owned by the Deployment. A failure after the Deployment removes everything carrying
     * the stream's labels: no half-deployed stream.
     */
    void deploy(KubernetesClient client, String namespace, Map<String, Object> root, Tenant tenant, Stream stream) {
        String key = Utils.sig40(stream.getId());
        HasMetadata owner = this.runNetworkPolicies.deploy(client, this.freemarkerRenderer, root, namespace, key,
                this.runNetworkPolicies.platformNamespace(), () -> {
                    Deployment deployment = client.apps().deployments().inNamespace(namespace)
                            .load(this.freemarkerRenderer.renderFromTemplate("stream.deployment.yaml.ftl", root)).item();
                    return client.apps().deployments().inNamespace(namespace).resource(deployment).create();
                });
        try {
            io.fabric8.kubernetes.api.model.Service service = client.services().inNamespace(namespace)
                    .load(this.freemarkerRenderer.renderFromTemplate("stream.service.yaml.ftl", root)).item();
            client.services().inNamespace(namespace).resource(service).create();
            if (this.runNetworkPolicies.isEnabled()) {
                NetworkPolicy clients = Serialization.unmarshal(
                        this.freemarkerRenderer.renderFromTemplateAsString("stream.network-policy-clients.yaml.ftl", root), NetworkPolicy.class);
                if (owner != null && owner.getMetadata() != null && owner.getMetadata().getUid() != null) {
                    clients.getMetadata().setOwnerReferences(List.of(new OwnerReferenceBuilder()
                            .withApiVersion(owner.getApiVersion()).withKind(owner.getKind())
                            .withName(owner.getMetadata().getName()).withUid(owner.getMetadata().getUid()).build()));
                }
                client.network().v1().networkPolicies().inNamespace(namespace).resource(clients).create();
            }
        } catch (RuntimeException e) {
            log.error("Stream {}: incomplete deployment, its objects are removed", stream.getId(), e);
            if (owner != null) {
                try {
                    client.resource(owner).inNamespace(namespace).withPropagationPolicy(DeletionPropagation.BACKGROUND).delete();
                } catch (RuntimeException deletion) {
                    log.error("Stream {}: cannot delete the Deployment", stream.getId(), deletion);
                }
            }
            this.kubernetesUtils.deleteAllResourcesWithLabels(client, namespace, labels(tenant, stream)).block();
            throw e;
        }
    }

    private Mono<Long> scale(Tenant tenant, Stream stream, int replicas) {
        return (replicas == 0 ? targetInUse(tenant, stream) : target(tenant, stream))
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
                    String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                    // `replicas` by patch, not `scale()`: the deployments/scale subresource is not granted
                    // by the graal-scheduler Role. `toList()` and not `count()`: Stream.count() of a list (known
                    // size) does NOT execute the map — no PATCH went out (measured on the simulated apiserver).
                    return (long) kubernetesClient.apps().deployments().inNamespace(namespace).withLabels(labels(tenant, stream))
                            .resources()
                            .map(d -> d.edit(deployment -> {
                                deployment.getSpec().setReplicas(replicas);
                                return deployment;
                            }))
                            .toList()
                            .size();
                }).subscribeOn(Schedulers.boundedElastic()))
                .flatMap(count -> count == 0
                        ? Mono.error(StandardErrorCodes.STREAM_NOT_FOUND.wrapAsException(stream.getId()))
                        : Mono.just(count));
    }

    @Override
    public Mono<Void> start(Tenant tenant, Stream stream) {
        return scale(tenant, stream, 1).then();
    }

    /** Stopping = 0 replicas. The data (emptyDir) goes with the pod. */
    @Override
    public Mono<Void> stop(Tenant tenant, Stream stream) {
        return scale(tenant, stream, 0).then();
    }

    @Override
    public Mono<Void> delete(Tenant tenant, Stream stream) {
        if (stream.getInfrastructureId() == null) {
            return Mono.empty();
        }
        return InfrastructureInUse.find(this.infrastructureManagerInputPort, tenant, stream.getInfrastructureId())
                .flatMap(infrastructure -> infrastructure.getTarget() instanceof KubernetesTarget target
                        ? this.kubernetesClientFactory.usingKubeClientWhen(target, kubernetesClient ->
                        this.kubernetesUtils.deleteAllResourcesWithLabels(kubernetesClient, this.namespaceUtils.getRunNamespace(tenant, target), labels(tenant, stream)))
                        : Mono.empty())
                .then();
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, Stream stream, String cursor) {
        return Mono.error(new FeatureDisabledException("stream.logs"));
    }

    /**
     * {@code running} (replica ready), {@code starting} (pod present, not ready yet — image pull,
     * JVM startup: Pulsar standalone takes one to two minutes), {@code stopped} (0 replicas wanted),
     * {@code failed} (image not found, restart loop), {@code unknown} (no Deployment).
     */
    @Override
    public Mono<String> findStatus(Tenant tenant, Stream stream) {
        return targetInUse(tenant, stream).flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
            String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
            List<Deployment> deployments = kubernetesClient.apps().deployments().inNamespace(namespace)
                    .withLabels(labels(tenant, stream)).list().getItems();
            if (deployments.isEmpty()) {
                return "unknown";
            }
            List<Pod> pods = kubernetesClient.pods().inNamespace(namespace).withLabels(labels(tenant, stream)).list().getItems();
            return KubernetesEndpointSchedulerAdapter.status(deployments.get(0), pods);
        }).subscribeOn(Schedulers.boundedElastic()));
    }

    /** Nothing in the cluster depends on the fields a PATCH changes (name, description): no write. */
    @Override
    public Mono<Void> update(Tenant tenant, Stream stream) {
        return Mono.empty();
    }

    /** For tests: the model of a stream, without a cluster. */
    Map<String, Object> modelFor(Tenant tenant, Stream stream, Map<String, InstanceType> instanceTypes, String namespace) {
        return model(tenant, stream, instanceTypes.get(instanceTypeOf(stream)), namespace);
    }
}

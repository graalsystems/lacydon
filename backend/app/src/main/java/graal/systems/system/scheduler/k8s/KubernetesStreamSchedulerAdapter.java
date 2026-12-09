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
 * Les flux GÉRÉS (dettes 53 et 57, soldées le 2026-10-19) : un flux Kafka ou Pulsar = une NetworkPolicy
 * de run, un Deployment d'UNE réplique et un Service ClusterIP dans {@code graal-run}, sur les images du
 * dépôt ({@code runtime-images/kafka}, {@code runtime-images/pulsar}) tirées de Harbor par
 * {@code graal.runtime.images.kafka} / {@code .pulsar}.
 *
 * <ul>
 *   <li><strong>Kafka</strong> : un nœud KRaft combiné (broker + contrôleur), sans ZooKeeper,
 *       {@code PLAINTEXT} sur 9092, contrôleur sur 9093 (dans le pod seulement), annoncé sous le nom
 *       du Service ;</li>
 *   <li><strong>Pulsar</strong> : {@code pulsar standalone} (broker, BookKeeper et métadonnées dans le
 *       même processus), binaire sur 6650, admin HTTP sur 8080, annoncé sous le nom du Service.</li>
 * </ul>
 *
 * <p>Ni Secret (règle 9 de {@code backend/CLAUDE.md} : l'image est dans le projet PUBLIC
 * {@code graal-runtime}, aucun secret de pull ; le moteur n'a pas d'authentification), ni ServiceAccount,
 * ni Ingress, ni ConfigMap, ni PVC (le Role {@code graal-scheduler} n'accorde ni {@code persistentvolumeclaims}
 * ni {@code statefulsets}) : les données vivent dans un {@code emptyDir} et <strong>ne survivent pas à
 * l'arrêt</strong> du flux (réplique à 0) ni au déplacement du pod. Racine en lecture seule, PSA
 * restricted, ressources plafonnées à la LimitRange de {@code graal-run} (2 CPU, 4 Gi par conteneur).</p>
 *
 * <p><strong>Qui joint le flux</strong> : la NetworkPolicy du run ({@code network-policies-run.yaml.ftl})
 * ouvre l'ENTRÉE aux pods de graal-api et aux pods des runs du MÊME locataire (labels {@code tenant_id}
 * et {@code graal.systems/run-id}, posés par les gabarits, jamais par l'utilisateur) ; une seconde
 * policy ({@code stream.network-policy-clients.yaml.ftl}) ouvre la SORTIE de ces mêmes pods vers le
 * flux, sur ses seuls ports — sans elle, la policy de chaque run (egress : son run, le DNS, la
 * plateforme) les empêcherait de l'atteindre. Un flux n'a pas de projet : la frontière est le locataire.</p>
 */
@Slf4j
@Service
public class KubernetesStreamSchedulerAdapter implements StreamSchedulerAdapter {

    /** Version d'Apache Kafka de {@code runtime-images/kafka} (FROM apache/kafka). */
    public static final String KAFKA_VERSION = "4.3.1";
    /** Version d'Apache Pulsar de {@code runtime-images/pulsar} (FROM apachepulsar/pulsar). */
    public static final String PULSAR_VERSION = "4.0.14";

    static final int KAFKA_PORT = 9092;
    static final int KAFKA_CONTROLLER_PORT = 9093;
    static final int PULSAR_PORT = 6650;
    static final int PULSAR_HTTP_PORT = 8080;

    /** Plafonds de la LimitRange de {@code graal-run} (plateforme hôte), par conteneur. */
    static final double MAX_CPUS = 2.0;
    static final long MAX_MEMORY_MI = 4096;

    /** Les clés que l'ordonnanceur pose lui-même : la configuration de l'utilisateur ne les remplace pas. */
    static final Set<String> RESERVED_KAFKA_KEYS = Set.of(
            "node.id", "process.roles", "listeners", "advertised.listeners", "controller.listener.names",
            "listener.security.protocol.map", "controller.quorum.voters", "controller.quorum.bootstrap.servers",
            "log.dirs", "log.dir", "metadata.log.dir", "inter.broker.listener.name", "broker.id",
            "offsets.topic.replication.factor", "transaction.state.log.replication.factor",
            "transaction.state.log.min.isr");
    /**
     * Les variables que lisent les scripts de l'image ou la JVM, pas {@code server.properties} : une clé de
     * l'utilisateur qui s'y traduirait ({@code heap.opts} → {@code KAFKA_HEAP_OPTS}) est refusée.
     */
    static final Set<String> RESERVED_KAFKA_ENV = Set.of(
            "KAFKA_HEAP_OPTS", "KAFKA_OPTS", "KAFKA_JMX_OPTS", "KAFKA_JMX_PORT", "KAFKA_JMX_HOSTNAME",
            "KAFKA_JVM_PERFORMANCE_OPTS", "KAFKA_GC_LOG_OPTS", "KAFKA_LOG4J_OPTS", "KAFKA_LOG4J_ROOT_LOGLEVEL",
            "KAFKA_LOG4J_LOGGERS", "KAFKA_TOOLS_LOG4J_LOGLEVEL", "KAFKA_VERSION", "KAFKA_DEBUG", "KAFKA_NODE_ID",
            "KAFKA_PROCESS_ROLES", "KAFKA_CLUSTER_ID");
    private static final Pattern CONF_KEY_DASHED = Pattern.compile("[a-z][a-z0-9-]*(\\.[a-z0-9-]+)*");
    static final int MAX_CONF_ENTRIES = 64;
    static final int MAX_CONF_VALUE = 1024;

    /** F9.8 (ADR 0053) : variables OTEL_* du pod du flux. Absent (tests construits à la main) : le défaut du gabarit. */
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

    // --- le modèle --------------------------------------------------------------------------------

    /** Le moteur d'un flux géré, qui est aussi la clé de son image ({@code graal.runtime.images.<moteur>}). */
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

    /** Le nom du Deployment et du Service : une lettre d'abord (DNS-1035), 43 caractères. */
    static String resourceName(String streamId) {
        return "st-" + Utils.sig40(streamId);
    }

    static Map<String, String> labels(Tenant tenant, Stream stream) {
        Map<String, String> labels = new HashMap<>();
        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
        labels.put(KubernetesUtils.STREAM_ID, stream.getId());
        return labels;
    }

    /** Les ports que le flux expose : ceux du Service, et les seuls que la sortie des runs du locataire atteint. */
    static List<Integer> ports(String engine) {
        return RuntimeImageResolver.KAFKA.equals(engine) ? List.of(KAFKA_PORT) : List.of(PULSAR_PORT, PULSAR_HTTP_PORT);
    }

    /** L'adresse d'amorçage telle qu'un pod de {@code graal-run} la résout. */
    static String address(String engine, String name, String namespace) {
        String host = name + "." + namespace + ".svc";
        return RuntimeImageResolver.KAFKA.equals(engine) ? host + ":" + KAFKA_PORT : "pulsar://" + host + ":" + PULSAR_PORT;
    }

    /** Le type d'instance du broker : {@code broker_instance_type}, à défaut {@code instance_type}. */
    static String instanceTypeOf(Stream stream) {
        ManagedStreamOptions options = (ManagedStreamOptions) stream.getOptions();
        String broker = options instanceof KafkaOptions k ? k.getBrokerInstanceType()
                : options instanceof PulsarOptions p ? p.getBrokerInstanceType() : null;
        return StringUtils.isNotBlank(broker) ? broker.trim() : StringUtils.trimToNull(options.getInstanceType());
    }

    /** Les cœurs, plafonnés à la LimitRange ; au format Kubernetes ({@code 2}, {@code 500m}). */
    static String cpu(InstanceType type) {
        double cpus = Math.min(MAX_CPUS, type.getCpus() <= 0 ? 1.0 : type.getCpus());
        long milli = Math.max(100, Math.round(cpus * 1000));
        return milli % 1000 == 0 ? Long.toString(milli / 1000) : milli + "m";
    }

    /**
     * Le plancher d'un moteur. Mesuré sur dev le 2026-10-19 : un Pulsar standalone sur l'instance D0
     * (250m / 512M) restait `starting` après 8 min ; un Kafka KRaft y démarrait. Pulsar : 1 CPU / 3072 Mi ;
     * Kafka : 500m / 1024 Mi. Toujours sous la LimitRange (2 CPU / 4096 Mi).
     */
    static long floorMemoryMi(String engine) {
        return RuntimeImageResolver.PULSAR.equals(engine) ? 3072 : RuntimeImageResolver.KAFKA.equals(engine) ? 1024 : 0;
    }

    static double floorCpus(String engine) {
        return RuntimeImageResolver.PULSAR.equals(engine) ? 1.0 : RuntimeImageResolver.KAFKA.equals(engine) ? 0.5 : 0;
    }

    /** Les cœurs du type d'instance relevés au plancher du moteur, plafonnés à la LimitRange. */
    static String cpu(InstanceType type, String engine) {
        InstanceType floored = new InstanceType();
        floored.setCpus(Math.max(type.getCpus() <= 0 ? 1.0 : type.getCpus(), floorCpus(engine)));
        return cpu(floored);
    }

    /** La mémoire en Mi, plafonnée à la LimitRange. */
    static long memoryMi(InstanceType type) {
        long mi = type.getMemory() == null ? 1024 : type.getMemory().toMegabytes();
        return Math.max(512, Math.min(MAX_MEMORY_MI, mi));
    }

    /**
     * L'identifiant de cluster KRaft : les 16 octets de l'UUID du flux en base64 URL sans remplissage
     * (22 caractères, la forme de {@code kafka-storage random-uuid}). Stable : un redémarrage du conteneur
     * relit son répertoire déjà formaté.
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
     * La configuration Kafka de l'utilisateur ({@code options.conf}) en variables {@code KAFKA_*} que lisent
     * les scripts de l'image amont ({@code log.retention.hours} → {@code KAFKA_LOG_RETENTION_HOURS},
     * {@code -} → {@code __}). Clé hors grammaire, clé réservée (écoutes, rôles, quorum, répertoires,
     * réplication), valeur trop longue ou trop d'entrées : 400 {@code STREAM_INVALID}, avant tout objet.
     * Les valeurs sont rendues par {@code ?json_string} : aucune n'injecte de YAML.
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
     * Pulsar standalone lit {@code conf/standalone.conf}, que la racine en lecture seule et
     * {@code graal-pulsar-start} figent : aucune configuration de l'utilisateur n'est appliquée. Plutôt
     * qu'ignorée en silence, une {@code conf} non vide est refusée.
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
            // Tas de la JVM : la moitié du conteneur (le reste : cache de pages, tampons réseau, JIT).
            root.put("heapMi", memoryMi / 2);
            root.put("kafkaConf", kafkaConf(((KafkaOptions) stream.getOptions()).getConf()));
        } else {
            pulsarConf(((PulsarOptions) stream.getOptions()).getConf());
            // Standalone : tas et mémoire directe (BookKeeper, broker) à 35 % chacun ; le défaut amont
            // (-Xmx2g, MaxDirectMemorySize=4g) dépasse à lui seul la LimitRange.
            root.put("heapMi", memoryMi * 35 / 100);
            root.put("directMi", memoryMi * 35 / 100);
        }
        // La NetworkPolicy de run choisit ses pods par `run.id` : pour un flux, son id. Entrée : graal-api
        // (namespace de la plateforme + labels de ses pods) et les runs du MÊME locataire.
        root.put("run", Map.of("id", stream.getId()));
        root.put("ingressPodLabels", this.runNetworkPolicies.platformApiLabels());
        root.put("ingressTenantRuns", tenant.getId());
        if (this.runTelemetry != null) {
            // F9.8 : le pod du flux reçoit OTEL_* (nom graal-stream, identifiants en attributs).
            Map<String, String> ids = new java.util.LinkedHashMap<>();
            ids.put("graal.tenant.id", tenant.getId());
            ids.put("graal.stream.id", stream.getId());
            root.put("otel", this.runTelemetry.env("graal-stream", ids));
        }
        return root;
    }

    // --- le port -----------------------------------------------------------------------------------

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

    /** Le namespace de l'infrastructure du flux (2026-10-26) ; absent (tests à la main) : celui des runs. */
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

    /** La cible où DÉPLOYER : {@link #target}, plus le refus des charges servies (revue du 2026-10-24, {@link RelayedWorkloads}). */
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
        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, stream.getInfrastructureId())
                .switchIfEmpty(Mono.error(StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.wrapAsException(stream.getInfrastructureId())))
                .flatMap(infrastructure -> infrastructure.getTarget() instanceof KubernetesTarget target
                        ? Mono.just(target)
                        : Mono.error(StandardErrorCodes.INFRASTRUCTURE_CONFIGURATION_ERROR.wrapAsException()));
    }

    /** {@code adminPassword} et {@code rules} sont ignorés : le moteur n'a pas d'authentification, et l'egress du flux est celui du run. */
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
     * NetworkPolicy du run (amorce, Deployment, policy possédée), Service, puis la policy de sortie des
     * runs du locataire, possédée par le Deployment. Un échec après le Deployment retire tout ce qui porte
     * les labels du flux : pas de flux à moitié déployé.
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
            log.error("Flux {} : déploiement incomplet, ses objets sont retirés", stream.getId(), e);
            if (owner != null) {
                try {
                    client.resource(owner).inNamespace(namespace).withPropagationPolicy(DeletionPropagation.BACKGROUND).delete();
                } catch (RuntimeException deletion) {
                    log.error("Flux {} : suppression du Deployment impossible", stream.getId(), deletion);
                }
            }
            this.kubernetesUtils.deleteAllResourcesWithLabels(client, namespace, labels(tenant, stream)).block();
            throw e;
        }
    }

    private Mono<Long> scale(Tenant tenant, Stream stream, int replicas) {
        return target(tenant, stream).flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
                    String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                    // `replicas` par patch, pas `scale()` : la sous-ressource deployments/scale n'est pas accordée
                    // par le Role graal-scheduler. `toList()` et pas `count()` : Stream.count() d'une liste (taille
                    // connue) n'exécute PAS le map — aucun PATCH ne partait (mesuré sur l'apiserver simulé).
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

    /** Arrêter = 0 réplique. Les données (emptyDir) partent avec le pod. */
    @Override
    public Mono<Void> stop(Tenant tenant, Stream stream) {
        return scale(tenant, stream, 0).then();
    }

    @Override
    public Mono<Void> delete(Tenant tenant, Stream stream) {
        if (stream.getInfrastructureId() == null) {
            return Mono.empty();
        }
        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, stream.getInfrastructureId())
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
     * {@code running} (réplique prête), {@code starting} (pod présent, pas encore prêt — tirage de l'image,
     * démarrage de la JVM : Pulsar standalone met une à deux minutes), {@code stopped} (0 réplique voulue),
     * {@code failed} (image introuvable, boucle de redémarrage), {@code unknown} (aucun Deployment).
     */
    @Override
    public Mono<String> findStatus(Tenant tenant, Stream stream) {
        return target(tenant, stream).flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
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

    /** Rien du cluster ne dépend des champs qu'un PATCH change (nom, description) : aucune écriture. */
    @Override
    public Mono<Void> update(Tenant tenant, Stream stream) {
        return Mono.empty();
    }

    /** Pour les tests : le modèle d'un flux, sans cluster. */
    Map<String, Object> modelFor(Tenant tenant, Stream stream, Map<String, InstanceType> instanceTypes, String namespace) {
        return model(tenant, stream, instanceTypes.get(instanceTypeOf(stream)), namespace);
    }
}

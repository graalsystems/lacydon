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
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Tenant;
import graal.systems.core.Utils;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.DataStore;
import graal.systems.system.Infrastructure;
import graal.systems.system.InstanceType;
import graal.systems.system.LogEntry;
import graal.systems.system.PagedLogs;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.DataStoreSchedulerAdapter;
import graal.systems.system.DataStoreCredentials;
import graal.systems.system.adapter.DataStoreEngine;
import graal.systems.system.DataStorePort;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.DeletionPropagation;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The MANAGED non-SQL data stores (ADR 0120 §2): a multi-replica StatefulSet rendered by graal (neither
 * operator nor CRD, ADR 0018) in the namespace of the infrastructure that is TRUSTED and private to the
 * tenant — the place rule of a managed warehouse (ADR 0100), {@link RelayedWorkloads#managedRefusal} with the
 * kind {@link RelayedWorkloads#MANAGED_DATASTORE}.
 *
 * <p>Rendering order taken from the dedicated Trino: StatefulSet at ZERO replicas, then ClusterIP Service,
 * headless Service ({@code publishNotReadyAddresses}), NetworkPolicy and Secrets, all owned by the
 * StatefulSet; then scale up to {@code replication.replicas}. No pod exists without its network policy. What
 * is specific to the engine (image, ports, StatefulSet template, secrets, addresses) comes from its {@link
 * DataStoreEngine}. Reuses without touching them the utilities of {@link
 * KubernetesManagedDatabaseSchedulerAdapter} ({@code cpu}, {@code memoryMi}, {@code ownerOf}, {@code
 * editWithRetry}, storage patterns).</p>
 */
@Slf4j
@org.springframework.stereotype.Service
public class KubernetesDataStoreSchedulerAdapter implements DataStoreSchedulerAdapter {

    static final String DEFAULT_STORAGE_SIZE = "10Gi";
    /** The membership label: a tenant pod that carries it with the data store's name reaches it on its client ports. */
    static final String CLIENT_LABEL = "graal.systems/datastore-client";
    static final String DATASTORE_ID = "datastore_id";
    /** Where the engine reads its certificate and key (read-only volume). */
    static final String TLS_PATH = "/etc/graal-tls";
    /** Log lines read per pod. */
    static final int LOG_LINES = 200;

    private static final Set<String> FAILED_REASONS = Set.of(
            "CrashLoopBackOff", "ImagePullBackOff", "ErrImagePull", "CreateContainerConfigError", "InvalidImageName");

    private final KubernetesClientFactory kubernetesClientFactory;
    private final FreemarkerRenderer freemarkerRenderer;
    private final InfrastructureManagerInputPort infrastructureManagerInputPort;
    private final InstanceTypeManagerInputPort instanceTypeManagerInputPort;
    private final NamespaceUtils namespaceUtils;
    private final RunNetworkPolicies runNetworkPolicies;
    /** The implemented engines (one {@link DataStoreEngine} bean each), without depending on the domain (off by its flag). */
    private final Map<String, DataStoreEngine> engines = new LinkedHashMap<>();
    private String maxStorage = "1Ti";

    @Autowired
    public KubernetesDataStoreSchedulerAdapter(KubernetesClientFactory kubernetesClientFactory, FreemarkerRenderer freemarkerRenderer,
                                               InfrastructureManagerInputPort infrastructureManagerInputPort,
                                               InstanceTypeManagerInputPort instanceTypeManagerInputPort, NamespaceUtils namespaceUtils,
                                               RunNetworkPolicies runNetworkPolicies, ObjectProvider<DataStoreEngine> engines) {
        this(kubernetesClientFactory, freemarkerRenderer, infrastructureManagerInputPort, instanceTypeManagerInputPort, namespaceUtils,
                runNetworkPolicies, engines.orderedStream().toList());
    }

    public KubernetesDataStoreSchedulerAdapter(KubernetesClientFactory kubernetesClientFactory, FreemarkerRenderer freemarkerRenderer,
                                               InfrastructureManagerInputPort infrastructureManagerInputPort,
                                               InstanceTypeManagerInputPort instanceTypeManagerInputPort, NamespaceUtils namespaceUtils,
                                               RunNetworkPolicies runNetworkPolicies, List<DataStoreEngine> engines) {
        this.kubernetesClientFactory = kubernetesClientFactory;
        this.freemarkerRenderer = freemarkerRenderer;
        this.infrastructureManagerInputPort = infrastructureManagerInputPort;
        this.instanceTypeManagerInputPort = instanceTypeManagerInputPort;
        this.namespaceUtils = namespaceUtils;
        this.runNetworkPolicies = runNetworkPolicies;
        for (DataStoreEngine engine : engines) {
            try {
                this.engines.put(engine.id(), engine);
            } catch (RuntimeException e) {
                // 501 stub of a switched-off module: nothing to register
            }
        }
    }

    /** The engine if it is usable (bean present, Harbor image); otherwise 501 {@code datastore.<engine>}. */
    DataStoreEngine require(String engine) {
        DataStoreEngine e = engine == null ? null : this.engines.get(engine);
        if (e == null || e.unavailable() != null) {
            throw new FeatureDisabledException("datastore." + engine);
        }
        return e;
    }

    /** The engine of THIS data store if it serves it (Neo4j Enterprise without an image: 501 {@code datastore.neo4j-enterprise}). */
    DataStoreEngine require(DataStore dataStore) {
        DataStoreEngine e = require(dataStore.getEngine());
        String feature = e.unavailableFeature(dataStore);
        if (feature != null) {
            throw new FeatureDisabledException(feature);
        }
        return e;
    }

    /** Cap on {@code storage_size} (Kubernetes quantity), {@code graal.datastore.max-storage}. */
    @Value("${graal.datastore.max-storage:1Ti}")
    void setMaxStorage(String maxStorage) {
        this.maxStorage = maxStorage;
    }

    // --- names -------------------------------------------------------------------------------------

    /** The name of the StatefulSet, Service and NetworkPolicy: a letter first (DNS-1035), 43 characters. */
    static String resourceName(String dataStoreId) {
        return "ds-" + Utils.sig40(dataStoreId);
    }

    static String headlessName(String dataStoreId) {
        return resourceName(dataStoreId) + "-hl";
    }

    static String secretName(String dataStoreId) {
        return resourceName(dataStoreId) + "-auth";
    }

    static String tlsSecretName(String dataStoreId) {
        return resourceName(dataStoreId) + "-tls";
    }

    static Map<String, String> labels(Tenant tenant, DataStore dataStore) {
        Map<String, String> labels = new HashMap<>();
        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
        labels.put(DATASTORE_ID, dataStore.getId());
        return labels;
    }

    /** {@code <service>.<namespace>.svc}: the host through which graal-api and runs reach the data store. */
    static String host(String dataStoreId, String namespace) {
        return resourceName(dataStoreId) + "." + namespace + ".svc";
    }

    /**
     * The names of the certificate: those of the Service ({@code <svc>.<ns>.svc} first, graal-api's host), those
     * of the headless Service, and {@code *.<headless>.<ns>.svc} — the name of EACH member, by which peers reach
     * each other in TLS.
     */
    static List<String> dnsNames(String dataStoreId, String namespace) {
        String name = resourceName(dataStoreId);
        String headless = headlessName(dataStoreId);
        List<String> names = new ArrayList<>(KubernetesManagedSqlEngineSchedulerAdapter.dnsNames(name, namespace));
        names.add(headless + "." + namespace + ".svc");
        names.add("*." + headless + "." + namespace + ".svc");
        names.add("*." + headless + "." + namespace + ".svc.cluster.local");
        return names;
    }

    // --- the model -------------------------------------------------------------------------------------

    Map<String, Object> model(Tenant tenant, DataStore dataStore, DataStoreEngine engine, InstanceType instanceType, String namespace,
                              int replicas) {
        Map<String, Object> root = new HashMap<>(engine.model(dataStore));
        root.put("tenant", tenant);
        root.put("dataStore", dataStore);
        root.put("engine", engine.id());
        root.put("name", resourceName(dataStore.getId()));
        root.put("headlessName", headlessName(dataStore.getId()));
        root.put("namespace", namespace);
        root.put("replicas", replicas);
        root.put("copies", dataStore.wantedCopies());
        root.put("image", engine.image(dataStore));
        // The subject of the data store's certificate (RFC 2253): OpenSearch recognizes its nodes by it (plugins.security.nodes_dn).
        root.put("certificateSubject", SelfSignedCertificate.subjectDn(dnsNames(dataStore.getId(), namespace)));
        root.put("supplementalGroups", engine.supplementalGroups());
        root.put("secretName", secretName(dataStore.getId()));
        root.put("tlsSecretName", tlsSecretName(dataStore.getId()));
        root.put("tlsPath", TLS_PATH);
        root.put("instanceType", instanceType.getId());
        root.put("cpu", KubernetesManagedDatabaseSchedulerAdapter.cpu(instanceType));
        root.put("memoryMi", KubernetesManagedDatabaseSchedulerAdapter.memoryMi(instanceType));
        root.put("storageSize", StringUtils.defaultIfBlank(dataStore.getStorageSize(), DEFAULT_STORAGE_SIZE));
        if (StringUtils.isNotBlank(dataStore.getStorageClass())) {
            root.put("storageClass", dataStore.getStorageClass().strip());
        }
        root.put("runAsUser", engine.runAsUser());
        root.put("podFsGroup", engine.runAsUser());
        List<Map<String, Object>> client = new ArrayList<>();
        List<Map<String, Object>> peer = new ArrayList<>();
        for (DataStorePort p : engine.ports(dataStore)) {
            Map<String, Object> port = new LinkedHashMap<>();
            port.put("name", p.name());
            port.put("port", p.port());
            (p.peer() ? peer : client).add(port);
        }
        List<Map<String, Object>> all = new ArrayList<>(client);
        all.addAll(peer);
        root.put("clientPorts", client);
        root.put("peerPorts", peer);
        root.put("allPorts", all);
        root.put("clientLabel", CLIENT_LABEL);
        // The tenant's RUNS run in graal.run.namespace, not in the data store's namespace.
        root.put("runNamespace", this.namespaceUtils.getRunNamespace(tenant));
        root.put("platformNamespace", this.runNetworkPolicies.platformNamespace());
        root.put("platformApiLabels", this.runNetworkPolicies.platformApiLabels());
        root.put("dnsNamespace", this.runNetworkPolicies.dnsNamespace());
        return root;
    }

    /** For tests: the model, without a cluster. */
    Map<String, Object> modelFor(Tenant tenant, DataStore dataStore, InstanceType instanceType, String namespace, int replicas) {
        return model(tenant, dataStore, require(dataStore), instanceType, namespace, replicas);
    }

    /** The name of the data volume of ordinal {@code ordinal} ({@code volumeClaimTemplates} {@code data}). */
    static String dataVolumeName(String dataStoreId, int ordinal) {
        return "data-" + resourceName(dataStoreId) + "-" + ordinal;
    }

    /** The name of member {@code ordinal}: the pod {@code <statefulset>-<ordinal>}, the engine's node or peer name. */
    public static String memberName(String dataStoreId, int ordinal) {
        return resourceName(dataStoreId) + "-" + ordinal;
    }

    // --- the place ---------------------------------------------------------------------------------------

    private Mono<KubernetesTarget> deployableTarget(Tenant tenant, DataStore dataStore) {
        if (StringUtils.isBlank(dataStore.getInfrastructureId())) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"));
        }
        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, dataStore.getInfrastructureId())
                .switchIfEmpty(Mono.error(StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.wrapAsException(dataStore.getInfrastructureId())))
                .flatMap(infrastructure -> {
                    Optional<InternalException> refused = RelayedWorkloads.managedRefusal(tenant, infrastructure, this.namespaceUtils,
                            RelayedWorkloads.MANAGED_DATASTORE);
                    return refused.isPresent() ? Mono.<KubernetesTarget>error(refused.get()) : Mono.just((KubernetesTarget) infrastructure.getTarget());
                });
    }

    /** The creation rule REPLAYED before any call to the cluster of an existing data store; empty without infrastructure. */
    private Mono<KubernetesTarget> existingTarget(Tenant tenant, DataStore dataStore) {
        return allowedTarget(tenant, dataStore, Mono.defer(() ->
                this.infrastructureManagerInputPort.findInfrastructureById(tenant, dataStore.getInfrastructureId())));
    }

    /** {@link #existingTarget} for what reads, stops or deletes the data store. */
    private Mono<KubernetesTarget> targetInUse(Tenant tenant, DataStore dataStore) {
        return allowedTarget(tenant, dataStore, Mono.defer(() ->
                InfrastructureInUse.find(this.infrastructureManagerInputPort, tenant, dataStore.getInfrastructureId())));
    }

    private Mono<KubernetesTarget> allowedTarget(Tenant tenant, DataStore dataStore, Mono<Infrastructure> where) {
        if (StringUtils.isBlank(dataStore.getInfrastructureId())) {
            return Mono.empty();
        }
        return where
                .flatMap(infrastructure -> {
                    Optional<InternalException> refused = RelayedWorkloads.managedRefusal(tenant, infrastructure, this.namespaceUtils,
                            RelayedWorkloads.MANAGED_DATASTORE);
                    return refused.isPresent() ? Mono.<KubernetesTarget>error(refused.get()) : Mono.just((KubernetesTarget) infrastructure.getTarget());
                });
    }

    /** Deleting or reading a state never reaches a cluster that the rule now refuses: said once in WARN. */
    private Mono<KubernetesTarget> reachableTargetOrNothing(Tenant tenant, DataStore dataStore, String gesture) {
        return targetInUse(tenant, dataStore)
                .onErrorResume(InternalException.class, e -> {
                    log.warn("Data store {}: {} without touching the cluster, infrastructure {} is no longer allowed ({})",
                            dataStore.getId(), gesture, dataStore.getInfrastructureId(), e.getMessage());
                    return Mono.empty();
                });
    }

    // --- the port ---------------------------------------------------------------------------------------

    @Override
    public Mono<Void> prepare(Tenant tenant, DataStore dataStore) {
        DataStoreEngine engine;
        try {
            engine = require(dataStore);
            String size = StringUtils.trimToNull(dataStore.getStorageSize());
            if (size != null && !KubernetesManagedDatabaseSchedulerAdapter.STORAGE_SIZE.matcher(size).matches()) {
                throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("storage_size", "a size such as 10Gi", size);
            }
            if (size != null && Quantity.parse(size).getNumericalAmount().compareTo(Quantity.parse(this.maxStorage).getNumericalAmount()) > 0) {
                throw StandardErrorCodes.DATASTORE_INVALID.wrapAsException("storage_size is above the limit of " + this.maxStorage);
            }
            String storageClass = StringUtils.trimToNull(dataStore.getStorageClass());
            if (storageClass != null && !KubernetesManagedDatabaseSchedulerAdapter.STORAGE_CLASS.matcher(storageClass).matches()) {
                throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("storage_class", "a storage class name", storageClass);
            }
        } catch (RuntimeException e) {
            return Mono.error(e);
        }
        if (!this.runNetworkPolicies.isEnabled()) {
            // Without a NetworkPolicy, nothing isolates the data store's pods: refusal (501) rather than an open deployment.
            return Mono.error(new FeatureDisabledException("datastore.network-policy"));
        }
        String instanceType = StringUtils.trimToNull(dataStore.getInstanceType());
        if (instanceType == null) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("instance_type"));
        }
        // Volumes on Ceph RBD, never on the node's disk: the storage class is required (like a managed warehouse).
        if (StringUtils.trimToNull(dataStore.getStorageClass()) == null) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("storage_class"));
        }
        return deployableTarget(tenant, dataStore)
                .flatMap(target -> this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(InstanceType::getId)
                        .flatMap(types -> types.containsKey(instanceType)
                                ? Mono.just(target)
                                : Mono.<KubernetesTarget>error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                                "instance_type", "a known instance type", instanceType))))
                .map(target -> {
                    String namespace = NamespaceUtils.targetNamespace(target);
                    dataStore.setInstanceType(instanceType);
                    dataStore.setStorageSize(StringUtils.defaultIfBlank(StringUtils.trimToNull(dataStore.getStorageSize()), DEFAULT_STORAGE_SIZE));
                    dataStore.setStorageClass(StringUtils.trimToNull(dataStore.getStorageClass()));
                    dataStore.setVersion(engine.version(dataStore));
                    dataStore.setEndpoints(new ArrayList<>(engine.endpoints(dataStore, host(dataStore.getId(), namespace))));
                    return target;
                })
                .then();
    }

    @Override
    public Mono<DataStore> create(Tenant tenant, DataStore dataStore, DataStoreCredentials credentials) {
        if (credentials == null || StringUtils.isAnyBlank(credentials.write(), credentials.read())) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("credentials"));
        }
        DataStoreEngine engine;
        try {
            engine = require(dataStore);
        } catch (RuntimeException e) {
            return Mono.error(e);
        }
        return Mono.zip(deployableTarget(tenant, dataStore),
                        this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(InstanceType::getId))
                .flatMap(t2 -> {
                    InstanceType type = t2.getT2().get(dataStore.getInstanceType());
                    if (type == null) {
                        return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("instance_type", "a known instance type",
                                dataStore.getInstanceType()));
                    }
                    return this.kubernetesClientFactory.usingKubeClient(t2.getT1(), client -> {
                        String namespace = NamespaceUtils.targetNamespace(t2.getT1());
                        SelfSignedCertificate certificate = SelfSignedCertificate.generate(dnsNames(dataStore.getId(), namespace), Instant.now(),
                                engine.mutualTls());
                        deploy(client, namespace, tenant, dataStore, engine, type, credentials, certificate);
                        // Public: graal-api pins it, a tenant client does too.
                        dataStore.setTlsCertificate(certificate.certificatePem());
                        dataStore.setEndpoints(new ArrayList<>(engine.endpoints(dataStore, host(dataStore.getId(), namespace))));
                        return dataStore;
                    }).subscribeOn(Schedulers.boundedElastic());
                });
    }

    /**
     * StatefulSet at ZERO replicas; Service, headless Service, NetworkPolicy and Secrets owned by it (its uid
     * only exists after its creation); then {@code replication.replicas}. A failure removes everything carrying
     * the data store's labels, volumes included: nothing has any data yet.
     */
    void deploy(KubernetesClient client, String namespace, Tenant tenant, DataStore dataStore, DataStoreEngine engine, InstanceType type,
                DataStoreCredentials credentials, SelfSignedCertificate certificate) {
        Map<String, Object> root = model(tenant, dataStore, engine, type, namespace, 0);
        String keysChecksum = keysChecksum(engine.secretData(dataStore, credentials));
        if (keysChecksum != null) {
            root.put("keysChecksum", keysChecksum);
        }
        try {
            StatefulSet toCreate = client.apps().statefulSets().inNamespace(namespace)
                    .load(this.freemarkerRenderer.renderFromTemplate(engine.statefulSetTemplate(), root)).item();
            StatefulSet created = client.apps().statefulSets().inNamespace(namespace).resource(toCreate).create();
            OwnerReference owner = KubernetesManagedDatabaseSchedulerAdapter.ownerOf(created);

            for (String template : List.of("datastore.service.yaml.ftl", "datastore.headless.yaml.ftl")) {
                Service service = client.services().inNamespace(namespace)
                        .load(this.freemarkerRenderer.renderFromTemplate(template, root)).item();
                service.getMetadata().setOwnerReferences(List.of(owner));
                client.services().inNamespace(namespace).resource(service).create();
            }

            NetworkPolicy policy = Serialization.unmarshal(
                    this.freemarkerRenderer.renderFromTemplateAsString("datastore.network-policy.yaml.ftl", root), NetworkPolicy.class);
            policy.getMetadata().setOwnerReferences(List.of(owner));
            client.network().v1().networkPolicies().inNamespace(namespace).resource(policy).create();

            Map<String, String> data = new LinkedHashMap<>();
            engine.secretData(dataStore, credentials).forEach((k, v) -> data.put(k, Base64.getEncoder().encodeToString(v.getBytes(StandardCharsets.UTF_8))));
            client.secrets().inNamespace(namespace).resource(new SecretBuilder()
                    .withNewMetadata().withName(secretName(dataStore.getId())).withNamespace(namespace)
                    .withLabels(labels(tenant, dataStore)).withOwnerReferences(owner).endMetadata()
                    .withType("Opaque").withData(data).build()).create();
            client.secrets().inNamespace(namespace).resource(tlsSecret(namespace, tenant, dataStore, owner, certificate)).create();

            int replicas = dataStore.wantedReplicas();
            KubernetesManagedDatabaseSchedulerAdapter.editWithRetry(
                    client.apps().statefulSets().inNamespace(namespace).withName(created.getMetadata().getName()), s -> {
                        s.getSpec().setReplicas(replicas);
                        return s;
                    });
        } catch (RuntimeException e) {
            log.error("Managed data store {}: incomplete deployment, its objects are removed", dataStore.getId(), e);
            try {
                removeObjects(client, namespace, dataStore.getId(), labels(tenant, dataStore), true);
            } catch (RuntimeException cleanup) {
                log.error("Managed data store {}: cleanup impossible", dataStore.getId(), cleanup);
            }
            throw e;
        }
    }

    static Secret tlsSecret(String namespace, Tenant tenant, DataStore dataStore, OwnerReference owner, SelfSignedCertificate certificate) {
        return new SecretBuilder()
                .withNewMetadata().withName(tlsSecretName(dataStore.getId())).withNamespace(namespace)
                .withLabels(labels(tenant, dataStore)).withOwnerReferences(owner).endMetadata()
                .withType("kubernetes.io/tls")
                .withData(Map.of(
                        "tls.crt", Base64.getEncoder().encodeToString(certificate.certificatePem().getBytes(StandardCharsets.US_ASCII)),
                        "tls.key", Base64.getEncoder().encodeToString(certificate.privateKeyPem().getBytes(StandardCharsets.US_ASCII))))
                .build();
    }

    /**
     * Removes what carries the data store's labels; volumes only if {@code purge}. Listed by label then deleted
     * BY NAME (the {@code graal-scheduler} Role does not grant {@code deletecollection}); Secrets by name only (no
     * {@code list secrets}) — they also go with the StatefulSet that owns them.
     */
    static void removeObjects(KubernetesClient client, String namespace, String dataStoreId, Map<String, String> labels, boolean purge) {
        for (StatefulSet s : client.apps().statefulSets().inNamespace(namespace).withLabels(labels).list().getItems()) {
            client.apps().statefulSets().inNamespace(namespace).withName(s.getMetadata().getName())
                    .withPropagationPolicy(DeletionPropagation.BACKGROUND).delete();
        }
        for (NetworkPolicy n : client.network().v1().networkPolicies().inNamespace(namespace).withLabels(labels).list().getItems()) {
            client.network().v1().networkPolicies().inNamespace(namespace).withName(n.getMetadata().getName()).delete();
        }
        for (Service sv : client.services().inNamespace(namespace).withLabels(labels).list().getItems()) {
            client.services().inNamespace(namespace).withName(sv.getMetadata().getName()).delete();
        }
        for (String secret : List.of(secretName(dataStoreId), tlsSecretName(dataStoreId))) {
            client.secrets().inNamespace(namespace).withName(secret).delete();
        }
        if (purge) {
            for (PersistentVolumeClaim pvc : client.persistentVolumeClaims().inNamespace(namespace).withLabels(labels).list().getItems()) {
                client.persistentVolumeClaims().inNamespace(namespace).withName(pvc.getMetadata().getName()).delete();
            }
        }
    }

    /**
     * The pod template annotation that carries the fingerprint of the keys ({@code gateway-api-keys}) read at
     * startup: a key added or removed changes it, and the StatefulSet restarts its pods (environment variable
     * read at startup only).
     */
    static final String KEYS_CHECKSUM_ANNOTATION = "graal.systems/keys-checksum";

    static String keysChecksum(Map<String, String> secretData) {
        String keys = secretData.get(EcphoriaEngine.GATEWAY_KEYS);
        return keys == null ? null : EcphoriaEngine.sha256(keys);
    }

    /**
     * The client keys and external clients of an existing data store (ADR 0126): the fingerprints Secret and the
     * NetworkPolicy are re-rendered from the new options; the StatefulSet changes (and the pods restart)
     * only if the fingerprints have changed. Replayed identically, it touches nothing. Only Ecphoria carries
     * client keys.
     */
    @Override
    public Mono<Void> updateAccess(Tenant tenant, DataStore dataStore, DataStoreCredentials credentials) {
        if (credentials == null || StringUtils.isAnyBlank(credentials.write(), credentials.read(), credentials.admin())) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("credentials"));
        }
        DataStoreEngine engine;
        try {
            engine = require(dataStore);
        } catch (RuntimeException e) {
            return Mono.error(e);
        }
        if (!(engine instanceof EcphoriaEngine)) {
            return Mono.error(new FeatureDisabledException("datastore." + dataStore.getEngine() + ".update-access"));
        }
        return Mono.zip(deployableTarget(tenant, dataStore),
                        this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(InstanceType::getId))
                .flatMap(t2 -> {
                    InstanceType type = t2.getT2().get(dataStore.getInstanceType());
                    if (type == null) {
                        return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("instance_type", "a known instance type",
                                dataStore.getInstanceType()));
                    }
                    return this.kubernetesClientFactory.usingKubeClient(t2.getT1(), client -> {
                        reconfigure(client, NamespaceUtils.targetNamespace(t2.getT1()), tenant, dataStore, engine, type, credentials);
                        return Boolean.TRUE;
                    }).subscribeOn(Schedulers.boundedElastic());
                })
                .then();
    }

    /** The action of {@link #updateAccess}, on a given client (tests play it against a simulated apiserver). */
    void reconfigure(KubernetesClient client, String namespace, Tenant tenant, DataStore dataStore, DataStoreEngine engine, InstanceType type,
                     DataStoreCredentials credentials) {
        String name = resourceName(dataStore.getId());
        StatefulSet statefulSet = client.apps().statefulSets().inNamespace(namespace).withName(name).get();
        if (statefulSet == null) {
            throw StandardErrorCodes.DATASTORE_NOT_FOUND.wrapAsException(dataStore.getId());
        }
        OwnerReference owner = KubernetesManagedDatabaseSchedulerAdapter.ownerOf(statefulSet);
        Map<String, Object> root = model(tenant, dataStore, engine, type, namespace, dataStore.wantedReplicas());

        // 1. The NetworkPolicy: re-rendered, owned by the StatefulSet as at creation. Created if it was missing.
        NetworkPolicy policy = Serialization.unmarshal(
                this.freemarkerRenderer.renderFromTemplateAsString("datastore.network-policy.yaml.ftl", root), NetworkPolicy.class);
        policy.getMetadata().setOwnerReferences(List.of(owner));
        NetworkPolicy existingPolicy = client.network().v1().networkPolicies().inNamespace(namespace).withName(name).get();
        if (existingPolicy == null) {
            client.network().v1().networkPolicies().inNamespace(namespace).resource(policy).create();
        } else if (!Objects.equals(existingPolicy.getSpec(), policy.getSpec())) {
            client.network().v1().networkPolicies().inNamespace(namespace).withName(name).edit(p -> {
                p.setSpec(policy.getSpec());
                return p;
            });
        }

        // 2. The fingerprints Secret (only the value that changes is rewritten).
        Map<String, String> wanted = new LinkedHashMap<>();
        engine.secretData(dataStore, credentials).forEach((k, v) -> wanted.put(k, Base64.getEncoder().encodeToString(v.getBytes(StandardCharsets.UTF_8))));
        Secret existingSecret = client.secrets().inNamespace(namespace).withName(secretName(dataStore.getId())).get();
        if (existingSecret == null) {
            throw StandardErrorCodes.DATASTORE_INVALID.wrapAsException("the key Secret of the data store is missing, its keys can not be changed");
        }
        String keysKey = EcphoriaEngine.GATEWAY_KEYS;
        boolean keysChanged = !Objects.equals(wanted.get(keysKey),
                existingSecret.getData() == null ? null : existingSecret.getData().get(keysKey));
        if (keysChanged) {
            client.secrets().inNamespace(namespace).withName(secretName(dataStore.getId())).edit(secret -> {
                Map<String, String> data = secret.getData() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(secret.getData());
                data.put(keysKey, wanted.get(keysKey));
                secret.setData(data);
                return secret;
            });
        }

        // 3. The pods re-read the keys at startup: the template annotation changes with the fingerprints, the
        //    StatefulSet
        // restarts them (RollingUpdate). Absent on a data store from before this annotation: set only if the keys
        // have changed.
        String checksum = keysChecksum(engine.secretData(dataStore, credentials));
        String current = statefulSet.getSpec().getTemplate().getMetadata() == null
                || statefulSet.getSpec().getTemplate().getMetadata().getAnnotations() == null ? null
                : statefulSet.getSpec().getTemplate().getMetadata().getAnnotations().get(KEYS_CHECKSUM_ANNOTATION);
        boolean roll = checksum != null && !checksum.equals(current) && (keysChanged || current != null);
        if (roll) {
            KubernetesManagedDatabaseSchedulerAdapter.editWithRetry(client.apps().statefulSets().inNamespace(namespace).withName(name), set -> {
                io.fabric8.kubernetes.api.model.ObjectMeta meta = set.getSpec().getTemplate().getMetadata();
                Map<String, String> annotations = meta.getAnnotations() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(meta.getAnnotations());
                annotations.put(KEYS_CHECKSUM_ANNOTATION, checksum);
                meta.setAnnotations(annotations);
                return set;
            });
            log.info("Data store {}: client keys changed, its pods restart to read them again", dataStore.getId());
        }
    }

    @Override
    public Mono<Void> scale(Tenant tenant, DataStore dataStore, int replicas) {
        return (replicas == 0 ? targetInUse(tenant, dataStore) : existingTarget(tenant, dataStore))
                .switchIfEmpty(Mono.error(StandardErrorCodes.DATASTORE_NOT_FOUND.wrapAsException(dataStore.getId())))
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    String namespace = NamespaceUtils.targetNamespace(target);
                    // By NAME, not by the listed element: the latter would replay the version read at listing (409 during a rollout).
                    return client.apps().statefulSets().inNamespace(namespace).withLabels(labels(tenant, dataStore))
                            .list().getItems().stream()
                            .map(s -> KubernetesManagedDatabaseSchedulerAdapter.editWithRetry(
                                    client.apps().statefulSets().inNamespace(namespace).withName(s.getMetadata().getName()), statefulSet -> {
                                        statefulSet.getSpec().setReplicas(replicas);
                                        return statefulSet;
                                    }))
                            .toList()
                            .size();
                }).subscribeOn(Schedulers.boundedElastic()))
                .flatMap(count -> count == 0
                        ? Mono.<Void>error(StandardErrorCodes.DATASTORE_NOT_FOUND.wrapAsException(dataStore.getId()))
                        : Mono.<Void>empty());
    }

    @Override
    public Mono<Void> start(Tenant tenant, DataStore dataStore) {
        return scale(tenant, dataStore, dataStore.wantedReplicas());
    }

    @Override
    public Mono<Void> stop(Tenant tenant, DataStore dataStore) {
        return scale(tenant, dataStore, 0);
    }

    @Override
    public Mono<Void> delete(Tenant tenant, DataStore dataStore, boolean purge) {
        return reachableTargetOrNothing(tenant, dataStore, "suppression")
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    removeObjects(client, NamespaceUtils.targetNamespace(target), dataStore.getId(), labels(tenant, dataStore), purge);
                    return Boolean.TRUE;
                }).subscribeOn(Schedulers.boundedElastic()))
                .then();
    }

    @Override
    public Mono<String> findStatus(Tenant tenant, DataStore dataStore) {
        return reachableTargetOrNothing(tenant, dataStore, "state")
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    String namespace = NamespaceUtils.targetNamespace(target);
                    List<StatefulSet> sets = client.apps().statefulSets().inNamespace(namespace).withLabels(labels(tenant, dataStore)).list().getItems();
                    if (sets.isEmpty()) {
                        return DataStore.UNKNOWN;
                    }
                    List<Pod> pods = client.pods().inNamespace(namespace).withLabels(labels(tenant, dataStore)).list().getItems();
                    return status(sets.get(0), pods);
                }).subscribeOn(Schedulers.boundedElastic()))
                .defaultIfEmpty(DataStore.UNKNOWN);
    }

    /**
     * {@code stopped} (0 wanted), {@code failed} (image not found, restart loop, missing Secret), {@code running}
     * (all ready), {@code starting} (none ready), {@code degraded} (some ready, not all: the data store serves,
     * without all its copies).
     */
    static String status(StatefulSet statefulSet, List<Pod> pods) {
        int wanted = statefulSet.getSpec() == null || statefulSet.getSpec().getReplicas() == null ? 1 : statefulSet.getSpec().getReplicas();
        int ready = statefulSet.getStatus() == null || statefulSet.getStatus().getReadyReplicas() == null ? 0 : statefulSet.getStatus().getReadyReplicas();
        if (wanted == 0) {
            return DataStore.STOPPED;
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
                if (reason != null && FAILED_REASONS.contains(reason)) {
                    return DataStore.FAILED;
                }
            }
        }
        // Measured on k3s on 2026-11-14: right after a start (0 → N), readyReplicas is still that of the previous
        // generation — the data store went "running" while its pods were being recreated. The count only holds if the
        // controller has seen the current spec, and only for pods actually ready and not being deleted.
        Long generation = statefulSet.getMetadata() == null ? null : statefulSet.getMetadata().getGeneration();
        Long observed = statefulSet.getStatus() == null ? null : statefulSet.getStatus().getObservedGeneration();
        if (generation != null && (observed == null || observed < generation)) {
            ready = 0;
        }
        long live = pods.stream().filter(KubernetesDataStoreSchedulerAdapter::readyAndLive).count();
        ready = (int) Math.min(ready, live);
        if (ready >= wanted) {
            return DataStore.RUNNING;
        }
        return ready == 0 ? DataStore.STARTING : DataStore.DEGRADED;
    }

    /** A ready pod (Ready condition true) that is not being deleted. */
    static boolean readyAndLive(Pod pod) {
        if (pod.getMetadata() != null && pod.getMetadata().getDeletionTimestamp() != null) {
            return false;
        }
        return pod.getStatus() != null && pod.getStatus().getConditions() != null && pod.getStatus().getConditions().stream()
                .anyMatch(c -> "Ready".equals(c.getType()) && "True".equals(c.getStatus()));
    }

    /** Interval between two reads of the removed pod. */
    static final java.time.Duration RETIRE_POLL = java.time.Duration.ofSeconds(2);

    /**
     * Lot 9: the pod of the removed ordinal is gone (read by NAME, {@code get pods}), then its volume is deleted
     * by NAME ({@code delete persistentvolumeclaims}) — the {@code whenScaled: Retain} policy would keep it, and
     * a later scale-up would give the new member an old cluster state. A pod still there after {@code timeout}:
     * explicit 503-like {@code DATASTORE_INVALID}, nothing deleted.
     */
    @Override
    public Mono<Void> retire(Tenant tenant, DataStore dataStore, int ordinal, java.time.Duration timeout) {
        return existingTarget(tenant, dataStore)
                .switchIfEmpty(Mono.error(StandardErrorCodes.DATASTORE_NOT_FOUND.wrapAsException(dataStore.getId())))
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    String namespace = NamespaceUtils.targetNamespace(target);
                    retireBlocking(client, namespace, dataStore.getId(), ordinal, timeout);
                    return Boolean.TRUE;
                }).subscribeOn(Schedulers.boundedElastic()))
                .then();
    }

    static void retireBlocking(KubernetesClient client, String namespace, String dataStoreId, int ordinal, java.time.Duration timeout) {
        String pod = memberName(dataStoreId, ordinal);
        long deadline = System.nanoTime() + timeout.toNanos();
        while (client.pods().inNamespace(namespace).withName(pod).get() != null) {
            if (System.nanoTime() > deadline) {
                throw StandardErrorCodes.DATASTORE_INVALID.wrapAsException("the member " + pod + " is still running after " + timeout
                        + ": its volume is kept, retry the scale-down once it is gone");
            }
            try {
                Thread.sleep(RETIRE_POLL.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while waiting for " + pod, e);
            }
        }
        client.persistentVolumeClaims().inNamespace(namespace).withName(dataVolumeName(dataStoreId, ordinal)).delete();
    }

    /** The annotation that multi-container templates put on the engine (Milvus, Neo4j). */
    static final String DEFAULT_CONTAINER_ANNOTATION = "kubectl.kubernetes.io/default-container";

    /**
     * The container whose log {@link #getLogs} reads, ALWAYS named: that of the annotation
     * {@value #DEFAULT_CONTAINER_ANNOTATION} if it is in the pod, otherwise the first one. The apiserver refuses
     * {@code pods/log} without a container on a pod that has several (400 "a container name must be specified")
     * and does not read the annotation — {@code kubectl} reads it on the client side, fabric8 8.0.0 does not for
     * {@code getLog()}. Measured on 2026-11-16 on k3s: a {@code running} Milvus (containers {@code milvus} and
     * {@code accounts}) returned an empty list. {@code null}: pod without a container.
     */
    static String logContainer(Pod pod) {
        List<String> names = pod.getSpec() == null || pod.getSpec().getContainers() == null ? List.of()
                : pod.getSpec().getContainers().stream().map(io.fabric8.kubernetes.api.model.Container::getName).toList();
        if (names.isEmpty()) {
            return null;
        }
        String annotated = pod.getMetadata().getAnnotations() == null ? null
                : pod.getMetadata().getAnnotations().get(DEFAULT_CONTAINER_ANNOTATION);
        return annotated != null && names.contains(annotated) ? annotated : names.get(0);
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, DataStore dataStore, String cursor) {
        return reachableTargetOrNothing(tenant, dataStore, "logs")
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    String namespace = NamespaceUtils.targetNamespace(target);
                    List<LogEntry> entries = new ArrayList<>();
                    for (Pod pod : client.pods().inNamespace(namespace).withLabels(labels(tenant, dataStore)).list().getItems()) {
                        String name = pod.getMetadata().getName();
                        String container = logContainer(pod);
                        String text;
                        try {
                            text = container == null
                                    ? client.pods().inNamespace(namespace).withName(name).tailingLines(LOG_LINES).getLog()
                                    : client.pods().inNamespace(namespace).withName(name).inContainer(container).tailingLines(LOG_LINES).getLog();
                        } catch (RuntimeException e) {
                            log.warn("Data store {}: log of pod {} unreadable ({})", dataStore.getId(), name, e.getClass().getSimpleName());
                            continue;
                        }
                        for (String line : StringUtils.defaultString(text).split("\n")) {
                            if (line.isBlank()) {
                                continue;
                            }
                            LogEntry entry = new LogEntry();
                            entry.setSource(name);
                            entry.setMessage(line);
                            entries.add(entry);
                        }
                    }
                    PagedLogs logs = new PagedLogs();
                    logs.setLogs(entries);
                    logs.setCursor("");
                    return logs;
                }).subscribeOn(Schedulers.boundedElastic()))
                .switchIfEmpty(Mono.fromSupplier(() -> {
                    PagedLogs logs = new PagedLogs();
                    logs.setLogs(List.of());
                    logs.setCursor("");
                    return logs;
                }));
    }
}

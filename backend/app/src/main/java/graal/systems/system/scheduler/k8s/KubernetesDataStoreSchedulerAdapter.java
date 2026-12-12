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
 * Les magasins GÉRÉS non SQL (ADR 0120 §2) : un StatefulSet multi-réplicas rendu par graal (ni opérateur ni CRD, ADR 0018)
 * dans le namespace de l'infrastructure FIABLE et privée au locataire — la règle de lieu d'un entrepôt géré (ADR 0100),
 * {@link RelayedWorkloads#managedRefusal} avec le kind {@link RelayedWorkloads#MANAGED_DATASTORE}.
 *
 * <p>Ordre de rendu repris du Trino dédié : StatefulSet à ZÉRO réplique, puis Service ClusterIP, Service headless
 * ({@code publishNotReadyAddresses}), NetworkPolicy et Secrets, tous possédés par le StatefulSet ; puis montée à
 * {@code replication.replicas}. Aucun pod n'existe sans sa politique réseau. Ce qui est propre au moteur (image, ports,
 * gabarit du StatefulSet, secrets, adresses) vient de son {@link DataStoreEngine}. Réutilise sans les toucher les
 * utilitaires de {@link KubernetesManagedDatabaseSchedulerAdapter} ({@code cpu}, {@code memoryMi}, {@code ownerOf},
 * {@code editWithRetry}, motifs de stockage).</p>
 */
@Slf4j
@org.springframework.stereotype.Service
public class KubernetesDataStoreSchedulerAdapter implements DataStoreSchedulerAdapter {

    static final String DEFAULT_STORAGE_SIZE = "10Gi";
    /** Le label d'appartenance : un pod du locataire qui le porte avec le nom du magasin le joint sur ses ports clients. */
    static final String CLIENT_LABEL = "graal.systems/datastore-client";
    static final String DATASTORE_ID = "datastore_id";
    /** Où le moteur lit son certificat et sa clé (volume en lecture seule). */
    static final String TLS_PATH = "/etc/graal-tls";
    /** Lignes de journal lues par pod. */
    static final int LOG_LINES = 200;

    private static final Set<String> FAILED_REASONS = Set.of(
            "CrashLoopBackOff", "ImagePullBackOff", "ErrImagePull", "CreateContainerConfigError", "InvalidImageName");

    private final KubernetesClientFactory kubernetesClientFactory;
    private final FreemarkerRenderer freemarkerRenderer;
    private final InfrastructureManagerInputPort infrastructureManagerInputPort;
    private final InstanceTypeManagerInputPort instanceTypeManagerInputPort;
    private final NamespaceUtils namespaceUtils;
    private final RunNetworkPolicies runNetworkPolicies;
    /** Les moteurs implémentés (un bean {@link DataStoreEngine} chacun), sans dépendre du domaine (coupé par son drapeau). */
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
                // bouchon 501 d'un module coupé : rien à enregistrer
            }
        }
    }

    /** Le moteur s'il sert (bean présent, image Harbor) ; sinon 501 {@code datastore.<engine>}. */
    DataStoreEngine require(String engine) {
        DataStoreEngine e = engine == null ? null : this.engines.get(engine);
        if (e == null || e.unavailable() != null) {
            throw new FeatureDisabledException("datastore." + engine);
        }
        return e;
    }

    /** Le moteur de CE magasin s'il le sert (Neo4j Enterprise sans image : 501 {@code datastore.neo4j-enterprise}). */
    DataStoreEngine require(DataStore dataStore) {
        DataStoreEngine e = require(dataStore.getEngine());
        String feature = e.unavailableFeature(dataStore);
        if (feature != null) {
            throw new FeatureDisabledException(feature);
        }
        return e;
    }

    /** Plafond de {@code storage_size} (quantité Kubernetes), {@code graal.datastore.max-storage}. */
    @Value("${graal.datastore.max-storage:1Ti}")
    void setMaxStorage(String maxStorage) {
        this.maxStorage = maxStorage;
    }

    // --- les noms ----------------------------------------------------------------------------------

    /** Le nom du StatefulSet, du Service et de la NetworkPolicy : une lettre d'abord (DNS-1035), 43 caractères. */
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

    /** {@code <service>.<namespace>.svc} : l'hôte par lequel graal-api et les runs joignent le magasin. */
    static String host(String dataStoreId, String namespace) {
        return resourceName(dataStoreId) + "." + namespace + ".svc";
    }

    /**
     * Les noms du certificat : ceux du Service ({@code <svc>.<ns>.svc} d'abord, l'hôte de graal-api), ceux du Service
     * headless, et {@code *.<headless>.<ns>.svc} — le nom de CHAQUE membre, par lequel les pairs se joignent en TLS.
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

    // --- le modèle -------------------------------------------------------------------------------------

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
        // Le sujet du certificat du magasin (RFC 2253) : OpenSearch y reconnaît ses nœuds (plugins.security.nodes_dn).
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
        // Les RUNS du locataire tournent dans graal.run.namespace, pas dans le namespace du magasin.
        root.put("runNamespace", this.namespaceUtils.getRunNamespace(tenant));
        root.put("platformNamespace", this.runNetworkPolicies.platformNamespace());
        root.put("platformApiLabels", this.runNetworkPolicies.platformApiLabels());
        root.put("dnsNamespace", this.runNetworkPolicies.dnsNamespace());
        return root;
    }

    /** Pour les tests : le modèle, sans cluster. */
    Map<String, Object> modelFor(Tenant tenant, DataStore dataStore, InstanceType instanceType, String namespace, int replicas) {
        return model(tenant, dataStore, require(dataStore), instanceType, namespace, replicas);
    }

    /** Le nom du volume de données de l'ordinal {@code ordinal} ({@code volumeClaimTemplates} {@code data}). */
    static String dataVolumeName(String dataStoreId, int ordinal) {
        return "data-" + resourceName(dataStoreId) + "-" + ordinal;
    }

    /** Le nom du membre {@code ordinal} : le pod {@code <statefulset>-<ordinal>}, nom de nœud ou de pair du moteur. */
    public static String memberName(String dataStoreId, int ordinal) {
        return resourceName(dataStoreId) + "-" + ordinal;
    }

    // --- le lieu -----------------------------------------------------------------------------------------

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

    /** La règle de création REJOUÉE avant tout appel au cluster d'un magasin existant ; vide sans infrastructure. */
    private Mono<KubernetesTarget> existingTarget(Tenant tenant, DataStore dataStore) {
        if (StringUtils.isBlank(dataStore.getInfrastructureId())) {
            return Mono.empty();
        }
        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, dataStore.getInfrastructureId())
                .flatMap(infrastructure -> {
                    Optional<InternalException> refused = RelayedWorkloads.managedRefusal(tenant, infrastructure, this.namespaceUtils,
                            RelayedWorkloads.MANAGED_DATASTORE);
                    return refused.isPresent() ? Mono.<KubernetesTarget>error(refused.get()) : Mono.just((KubernetesTarget) infrastructure.getTarget());
                });
    }

    /** Supprimer ou lire un état ne joint jamais un cluster que la règle refuse désormais : dit une fois en WARN. */
    private Mono<KubernetesTarget> reachableTargetOrNothing(Tenant tenant, DataStore dataStore, String gesture) {
        return existingTarget(tenant, dataStore)
                .onErrorResume(InternalException.class, e -> {
                    log.warn("Magasin {} : {} sans toucher au cluster, l'infrastructure {} n'est plus admise ({})",
                            dataStore.getId(), gesture, dataStore.getInfrastructureId(), e.getMessage());
                    return Mono.empty();
                });
    }

    // --- le port ----------------------------------------------------------------------------------------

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
            // Sans NetworkPolicy, rien n'isole les pods du magasin : refus (501) plutôt qu'un déploiement ouvert.
            return Mono.error(new FeatureDisabledException("datastore.network-policy"));
        }
        String instanceType = StringUtils.trimToNull(dataStore.getInstanceType());
        if (instanceType == null) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("instance_type"));
        }
        // Volumes sur Ceph RBD, jamais sur le disque du nœud : la classe de stockage est exigée (comme un entrepôt géré).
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
                        // Public : graal-api l'épingle, un client du locataire aussi.
                        dataStore.setTlsCertificate(certificate.certificatePem());
                        dataStore.setEndpoints(new ArrayList<>(engine.endpoints(dataStore, host(dataStore.getId(), namespace))));
                        return dataStore;
                    }).subscribeOn(Schedulers.boundedElastic());
                });
    }

    /**
     * StatefulSet à ZÉRO réplique ; Service, Service headless, NetworkPolicy et Secrets possédés par lui (son uid n'existe
     * qu'après sa création) ; puis {@code replication.replicas}. Un échec retire tout ce qui porte les labels du magasin,
     * volumes compris : rien n'a encore de données.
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
            log.error("Magasin géré {} : déploiement incomplet, ses objets sont retirés", dataStore.getId(), e);
            try {
                removeObjects(client, namespace, dataStore.getId(), labels(tenant, dataStore), true);
            } catch (RuntimeException cleanup) {
                log.error("Magasin géré {} : ménage impossible", dataStore.getId(), cleanup);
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
     * Retire ce qui porte les labels du magasin ; les volumes seulement si {@code purge}. Listés par label puis supprimés
     * PAR NOM (le Role {@code graal-scheduler} n'accorde pas {@code deletecollection}) ; les Secrets par nom seulement (pas
     * de {@code list secrets}) — ils partent aussi avec le StatefulSet qui les possède.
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
     * L'annotation du gabarit de pod qui porte l'empreinte des clés ({@code gateway-api-keys}) lues au démarrage : une clé
     * ajoutée ou retirée la change, et le StatefulSet relance ses pods (variable d'environnement lue au démarrage seulement).
     */
    static final String KEYS_CHECKSUM_ANNOTATION = "graal.systems/keys-checksum";

    static String keysChecksum(Map<String, String> secretData) {
        String keys = secretData.get(EcphoriaEngine.GATEWAY_KEYS);
        return keys == null ? null : EcphoriaEngine.sha256(keys);
    }

    /**
     * Les clés clientes et les clients externes d'un magasin existant (ADR 0126) : le Secret des empreintes et la
     * NetworkPolicy sont re-rendus depuis les nouvelles options ; le StatefulSet ne change (et les pods ne redémarrent)
     * que si les empreintes ont changé. Rejoué à l'identique, il ne touche à rien. Seul Ecphoria porte des clés clientes.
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

    /** Le geste de {@link #updateAccess}, sur un client donné (les tests le jouent contre un apiserver simulé). */
    void reconfigure(KubernetesClient client, String namespace, Tenant tenant, DataStore dataStore, DataStoreEngine engine, InstanceType type,
                     DataStoreCredentials credentials) {
        String name = resourceName(dataStore.getId());
        StatefulSet statefulSet = client.apps().statefulSets().inNamespace(namespace).withName(name).get();
        if (statefulSet == null) {
            throw StandardErrorCodes.DATASTORE_NOT_FOUND.wrapAsException(dataStore.getId());
        }
        OwnerReference owner = KubernetesManagedDatabaseSchedulerAdapter.ownerOf(statefulSet);
        Map<String, Object> root = model(tenant, dataStore, engine, type, namespace, dataStore.wantedReplicas());

        // 1. La NetworkPolicy : re-rendue, possédée par le StatefulSet comme à la création. Créée si elle manquait.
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

        // 2. Le Secret des empreintes (seule la valeur qui change est réécrite).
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

        // 3. Les pods relisent les clés au démarrage : l'annotation du gabarit change avec les empreintes, le StatefulSet les
        // relance (RollingUpdate). Absente sur un magasin d'avant cette annotation : posée seulement si les clés ont changé.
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
            log.info("Magasin {} : clés clientes modifiées, ses pods redémarrent pour les relire", dataStore.getId());
        }
    }

    @Override
    public Mono<Void> scale(Tenant tenant, DataStore dataStore, int replicas) {
        return existingTarget(tenant, dataStore)
                .switchIfEmpty(Mono.error(StandardErrorCodes.DATASTORE_NOT_FOUND.wrapAsException(dataStore.getId())))
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    String namespace = NamespaceUtils.targetNamespace(target);
                    // Par NOM, pas par l'élément listé : celui-ci rejouerait la version lue au listage (409 pendant un rollout).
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
        return reachableTargetOrNothing(tenant, dataStore, "état")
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
     * {@code stopped} (0 voulue), {@code failed} (image introuvable, boucle de redémarrage, Secret absent), {@code running}
     * (toutes prêtes), {@code starting} (aucune prête), {@code degraded} (certaines prêtes, pas toutes : le magasin sert,
     * sans toutes ses copies).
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
        // Mesuré sur k3s le 2026-11-14 : juste après un start (0 → N), readyReplicas est encore celui de la génération
        // précédente — le magasin passait « running » pendant que ses pods se recréaient. Le compte ne vaut que si le
        // contrôleur a vu la spec courante, et seulement pour des pods réellement prêts et non en cours de suppression.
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

    /** Un pod prêt (condition Ready vraie) et qui n'est pas en cours de suppression. */
    static boolean readyAndLive(Pod pod) {
        if (pod.getMetadata() != null && pod.getMetadata().getDeletionTimestamp() != null) {
            return false;
        }
        return pod.getStatus() != null && pod.getStatus().getConditions() != null && pod.getStatus().getConditions().stream()
                .anyMatch(c -> "Ready".equals(c.getType()) && "True".equals(c.getStatus()));
    }

    /** Intervalle entre deux lectures du pod retiré. */
    static final java.time.Duration RETIRE_POLL = java.time.Duration.ofSeconds(2);

    /**
     * Lot 9 : le pod de l'ordinal retiré est parti (lu par NOM, {@code get pods}), puis son volume est supprimé par NOM
     * ({@code delete persistentvolumeclaims}) — la politique {@code whenScaled: Retain} le garderait, et une montée
     * suivante rendrait au nouveau membre un vieil état de cluster. Un pod encore là après {@code timeout} : 503-like
     * {@code DATASTORE_INVALID} nommé, rien supprimé.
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

    /** L'annotation que les gabarits à plusieurs conteneurs posent sur le moteur (Milvus, Neo4j). */
    static final String DEFAULT_CONTAINER_ANNOTATION = "kubectl.kubernetes.io/default-container";

    /**
     * Le conteneur dont {@link #getLogs} lit le journal, TOUJOURS nommé : celui de l'annotation
     * {@value #DEFAULT_CONTAINER_ANNOTATION} s'il est dans le pod, sinon le premier. L'apiserver refuse {@code pods/log} sans
     * conteneur sur un pod qui en a plusieurs (400 « a container name must be specified ») et ne lit pas l'annotation —
     * {@code kubectl} la lit côté client, fabric8 8.0.0 non pour {@code getLog()}. Mesuré le 2026-11-16 sur k3s : un Milvus
     * {@code running} (conteneurs {@code milvus} et {@code accounts}) rendait une liste vide. {@code null} : pod sans conteneur.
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
        return reachableTargetOrNothing(tenant, dataStore, "journaux")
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
                            log.warn("Magasin {} : journal du pod {} illisible ({})", dataStore.getId(), name, e.getClass().getSimpleName());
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

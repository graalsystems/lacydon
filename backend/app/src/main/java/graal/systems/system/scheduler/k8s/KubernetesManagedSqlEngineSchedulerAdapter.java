package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.adapter.DataWarehouseRepositoryAdapter;
import graal.systems.system.adapter.DedicatedEngineCatalogAdapter;
import graal.systems.common.FreemarkerRenderer;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Tenant;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.DataWarehouse;
import graal.systems.system.Infrastructure;
import graal.systems.system.InstanceType;
import graal.systems.system.ManagedDataWarehouseOptions;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.StarburstOptions;
import graal.systems.system.TrinoOptions;
import graal.systems.system.adapter.ManagedSqlEngineSchedulerAdapter;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.DeletionPropagation;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The DEDICATED SQL engines of ADR 0100, lot 2: a Trino ({@code TrinoOptions} with an {@code infrastructure_id}) or a
 * Starburst, in the namespace of a TRUSTED infrastructure PRIVATE to the tenant — never {@code graal-run}, never the
 * platform's namespace nor {@code kube-*} ({@link RelayedWorkloads#managedDatabaseRefusal}, the same rule as lot 1).
 *
 * <p>Objects, all labelled with the tenant and the warehouse, all owned by the coordinator Deployment (one delete takes
 * them all; the explicit deletes are a second line): the coordinator and the workers ({@code dwh.deployment.yaml.ftl},
 * created at ZERO replica and scaled once the NetworkPolicy exists, so no pod of the engine ever runs unisolated), the
 * configuration ({@code dwh.configmap.yaml.ftl}), the Service ({@code dwh.service.yaml.ftl}: HTTPS 8443 for clients,
 * HTTP 8080 for the nodes only), the NetworkPolicy ({@code dwh.network-policies.yaml.ftl}) and the Secret (bcrypt hash
 * of the read-only account, TLS key, shared secret of the nodes, Starburst licence). No Ingress, no ServiceAccount
 * token, no PersistentVolumeClaim: the engine keeps no data of its own (catalog {@code tpch} in this lot).</p>
 *
 * <p>Verbs used are those of the {@code graal-scheduler} Role (dev/k3d/manifests, infra graal-runtime): create, get,
 * list, patch and delete — no update, and never a list of Secrets (deleted by name).</p>
 */
@Slf4j
@org.springframework.stereotype.Service
public class KubernetesManagedSqlEngineSchedulerAdapter implements ManagedSqlEngineSchedulerAdapter {

    static final String TRINO = "trino";
    static final String STARBURST = "starburst";
    static final String COORDINATOR = "coordinator";
    static final String WORKER = "worker";

    /** The account graal-api reads with: password file, read-only by the file access control, never an administrator. */
    public static final String READ_ONLY_USER = graal.systems.system.DataWarehouseEngines.DEDICATED_USER;
    /** The only catalog of a dedicated engine in this lot: generated data, no egress. */
    public static final String CATALOG = graal.systems.system.DataWarehouseEngines.DEDICATED_CATALOG;

    static final int HTTP_PORT = 8080;
    public static final int HTTPS_PORT = graal.systems.system.DataWarehouseEngines.DEDICATED_HTTPS_PORT;
    /** uid of the {@code trino} user of the image (deploy/graal values.yaml trino.runAsUser). */
    static final int RUN_AS_USER = 1000;
    static final long FLOOR_MEMORY_MI = 1024;
    static final int LICENCE_MAX_BYTES = 64 * 1024;

    private static final Set<String> FAILED_REASONS = Set.of(
            "CrashLoopBackOff", "ImagePullBackOff", "ErrImagePull", "CreateContainerConfigError", "InvalidImageName");
    private static final Pattern IMAGE_LINE = Pattern.compile("(?m)^\\s*image:\\s*\"?([^\"\\s]+)\"?\\s*$");
    private static final SecureRandom RANDOM = new SecureRandom();

    /** ADR 0114, K2 (PR 3): the policy of the KDCs of a declared realm ({@code graal.connections.allowed-cidrs}). */
    @lombok.Setter
    @org.springframework.beans.factory.annotation.Value("${graal.connections.allowed-cidrs:}")
    private String connectionsAllowedCidrs;

    /**
     * Review K2/K4 (minor 4): the cluster CIDRs that no KDC of a declared realm targets
     * ({@code KerberosKdcs#clusterAddresses}).
     */
    @lombok.Setter
    @org.springframework.beans.factory.annotation.Value("${graal.kerberos.cluster-cidrs:}")
    private String kerberosClusterCidrs;

    private final KubernetesClientFactory kubernetesClientFactory;
    private final FreemarkerRenderer freemarkerRenderer;
    private final InfrastructureManagerInputPort infrastructureManagerInputPort;
    private final InstanceTypeManagerInputPort instanceTypeManagerInputPort;
    private final NamespaceUtils namespaceUtils;
    private final RunNetworkPolicies runNetworkPolicies;
    private final String trinoImage;
    private final String trinoVersion;
    private final int maxWorkers;
    private final String starburstImage;
    /** The operator's licence, read once at startup from {@code licence-file}; never logged, never in git. */
    private final String starburstLicence;
    /**
     * The PLATFORM's credential for the PRIVATE proxy project of Starburst's registry ({@link #starburstPullImagePrefix}),
     * same pattern as the private GPU runtime images ({@link RegistryPullSecret#platformAuth}): a pull-only robot
     * ({@code robot$graal-starburst-puller}) whose name and password come from the graal vault
     * ({@code STARBURST_PULL_USERNAME} / {@code STARBURST_PULL_PASSWORD}, optional) through the chart. {@code null}:
     * the image is not under that prefix, no pull secret. Never logged.
     */
    private final RegistryPullSecret.Auth starburstPullAuth;

    /**
     * The operator's PRIVATE proxy project of Starburst's registry ({@code graal.datawarehouse.starburst.pull.image-prefix}):
     * an image under it is pulled with {@link #starburstPullAuth}. Empty (the default, DP-1 2026-11-12; before, an
     * operator's prefix written here): no image needs it, no pull secret is ever rendered.
     */
    private final String starburstPullImagePrefix;
    /**
     * Registries the images of dedicated engines must come from ({@code graal.datawarehouse.managed.image-registries},
     * the operator's admission rule mirrored); empty: no constraint (DP-1).
     */
    private final List<String> imageRegistries;
    private final String starburstUnavailable;

    public KubernetesManagedSqlEngineSchedulerAdapter(
            KubernetesClientFactory kubernetesClientFactory,
            FreemarkerRenderer freemarkerRenderer,
            InfrastructureManagerInputPort infrastructureManagerInputPort,
            InstanceTypeManagerInputPort instanceTypeManagerInputPort,
            NamespaceUtils namespaceUtils,
            RunNetworkPolicies runNetworkPolicies,
            String trinoImage,
            String trinoVersion,
            int maxWorkers,
            String starburstImage,
            String starburstLicenceFile) {
        this(kubernetesClientFactory, freemarkerRenderer, infrastructureManagerInputPort, instanceTypeManagerInputPort, namespaceUtils,
                runNetworkPolicies, trinoImage, trinoVersion, maxWorkers, starburstImage, starburstLicenceFile, "", "");
    }

    public KubernetesManagedSqlEngineSchedulerAdapter(
            KubernetesClientFactory kubernetesClientFactory,
            FreemarkerRenderer freemarkerRenderer,
            InfrastructureManagerInputPort infrastructureManagerInputPort,
            InstanceTypeManagerInputPort instanceTypeManagerInputPort,
            NamespaceUtils namespaceUtils,
            RunNetworkPolicies runNetworkPolicies,
            String trinoImage,
            String trinoVersion,
            int maxWorkers,
            String starburstImage,
            String starburstLicenceFile,
            String starburstPullUsername,
            String starburstPullPassword) {
        this(kubernetesClientFactory, freemarkerRenderer, infrastructureManagerInputPort, instanceTypeManagerInputPort, namespaceUtils,
                runNetworkPolicies, trinoImage, trinoVersion, maxWorkers, starburstImage, starburstLicenceFile, starburstPullUsername,
                starburstPullPassword, STARBURST_PULL_ROBOT, "");
    }

    /** The only Starburst pull account admitted by default: the pull-only robot of the {@code starburst-proxy} project. */
    static final String STARBURST_PULL_ROBOT = "robot$graal-starburst-puller";

    public KubernetesManagedSqlEngineSchedulerAdapter(
            KubernetesClientFactory kubernetesClientFactory,
            FreemarkerRenderer freemarkerRenderer,
            InfrastructureManagerInputPort infrastructureManagerInputPort,
            InstanceTypeManagerInputPort instanceTypeManagerInputPort,
            NamespaceUtils namespaceUtils,
            RunNetworkPolicies runNetworkPolicies,
            String trinoImage,
            String trinoVersion,
            int maxWorkers,
            String starburstImage,
            String starburstLicenceFile,
            String starburstPullUsername,
            String starburstPullPassword,
            String allowedPullUsernames,
            String runtimePrivatePullUsername) {
        this(kubernetesClientFactory, freemarkerRenderer, infrastructureManagerInputPort, instanceTypeManagerInputPort, namespaceUtils,
                runNetworkPolicies, trinoImage, trinoVersion, maxWorkers, starburstImage, starburstLicenceFile, starburstPullUsername,
                starburstPullPassword, allowedPullUsernames, runtimePrivatePullUsername, "", "");
    }

    @Autowired
    public KubernetesManagedSqlEngineSchedulerAdapter(
            KubernetesClientFactory kubernetesClientFactory,
            FreemarkerRenderer freemarkerRenderer,
            InfrastructureManagerInputPort infrastructureManagerInputPort,
            InstanceTypeManagerInputPort instanceTypeManagerInputPort,
            NamespaceUtils namespaceUtils,
            RunNetworkPolicies runNetworkPolicies,
            @Value("${graal.datawarehouse.managed.trino.image:}") String trinoImage,
            @Value("${graal.datawarehouse.managed.trino.version:483}") String trinoVersion,
            @Value("${graal.datawarehouse.managed.trino.max-workers:4}") int maxWorkers,
            @Value("${graal.datawarehouse.starburst.image:}") String starburstImage,
            @Value("${graal.datawarehouse.starburst.licence-file:}") String starburstLicenceFile,
            @Value("${graal.datawarehouse.starburst.pull.username:}") String starburstPullUsername,
            @Value("${graal.datawarehouse.starburst.pull.password:}") String starburstPullPassword,
            @Value("${graal.datawarehouse.starburst.pull.allowed-usernames:" + STARBURST_PULL_ROBOT + "}") String allowedPullUsernames,
            @Value("${graal.runtime.private-image.username:}") String runtimePrivatePullUsername,
            @Value("${" + KubernetesManagedDatabaseSchedulerAdapter.IMAGE_REGISTRIES + ":}") String imageRegistries,
            @Value("${graal.datawarehouse.starburst.pull.image-prefix:}") String starburstPullImagePrefix) {
        this.imageRegistries = graal.systems.system.ImageRegistryAllowlist.parse(imageRegistries);
        this.starburstPullImagePrefix = StringUtils.trimToEmpty(starburstPullImagePrefix);
        this.kubernetesClientFactory = kubernetesClientFactory;
        this.freemarkerRenderer = freemarkerRenderer;
        this.infrastructureManagerInputPort = infrastructureManagerInputPort;
        this.instanceTypeManagerInputPort = instanceTypeManagerInputPort;
        this.namespaceUtils = namespaceUtils;
        this.runNetworkPolicies = runNetworkPolicies;
        this.trinoImage = StringUtils.trimToEmpty(trinoImage);
        this.trinoVersion = StringUtils.defaultIfBlank(trinoVersion, "unknown");
        this.maxWorkers = Math.max(0, maxWorkers);
        this.starburstImage = StringUtils.trimToEmpty(starburstImage);
        String licence = null;
        RegistryPullSecret.Auth pullAuth = null;
        String unavailable = imageProblem(this.starburstImage, "graal.datawarehouse.starburst.image", this.imageRegistries);
        if (unavailable == null) {
            Licence read = readLicence(starburstLicenceFile);
            unavailable = read.problem();
            licence = read.content();
        }
        if (unavailable == null && isPrivateStarburstImage(this.starburstImage)) {
            // The private proxy project: without the platform's credential, the pods would never pull (ImagePullBackOff).
            String username = StringUtils.trimToEmpty(starburstPullUsername);
            String password = StringUtils.trimToEmpty(starburstPullPassword);
            if (username.isEmpty() || password.isEmpty()) {
                unavailable = "the Starburst image is under " + this.starburstPullImagePrefix
                        + " but graal.datawarehouse.starburst.pull.username/password are empty";
            } else if ((unavailable = pullAccountProblem(username, allowedPullUsernames, runtimePrivatePullUsername)) != null) {
                // Review of #466: a wrong account (the GPU robot, a personal or push account) never reaches a tenant's namespace.
                log.warn("Dedicated Starburst warehouses: pull account refused ({})", unavailable);
            } else {
                pullAuth = new RegistryPullSecret.Auth(graal.systems.system.TenantImages.registryOf(this.starburstImage), username, password);
            }
        }
        this.starburstLicence = licence;
        this.starburstPullAuth = pullAuth;
        if (unavailable == null) {
            unavailable = foreignImageOfStarburst();
        }
        this.starburstUnavailable = unavailable;
        if (unavailable == null) {
            log.info("Dedicated Starburst warehouses: open (image {}, operator's license read, no metastore proxy)", this.starburstImage);
        } else {
            log.info("Dedicated Starburst warehouses: 501 datawarehouse.starburst ({})", unavailable);
        }
    }

    // --- startup conditions of Starburst (ADR 0100 §2) ---------------------------------------------------------------

    /**
     * The Starburst pull account, checked once at startup (review of #466): it lands in a Secret of the TENANT's
     * namespace, so only the pull-only robot of the {@code starburst-proxy} project may be used — an account of the
     * allow-list ({@code graal.datawarehouse.starburst.pull.allowed-usernames}, comma separated,
     * {@value #STARBURST_PULL_ROBOT} by default), never the robot of the private runtime images
     * ({@code graal.runtime.private-image.username}), whose scope is another project. {@code null}: admitted. The
     * message never carries the password.
     */
    static String pullAccountProblem(String username, String allowedUsernames, String runtimePrivatePullUsername) {
        String runtime = StringUtils.trimToEmpty(runtimePrivatePullUsername);
        if (!runtime.isEmpty() && runtime.equals(username)) {
            return "graal.datawarehouse.starburst.pull.username is the account of the private runtime images (graal.runtime.private-image.username)";
        }
        java.util.Set<String> allowed = java.util.Arrays.stream(StringUtils.defaultString(allowedUsernames).split(","))
                .map(String::trim).filter(a -> !a.isEmpty()).collect(java.util.stream.Collectors.toSet());
        if (!allowed.contains(username)) {
            return "graal.datawarehouse.starburst.pull.username is not in graal.datawarehouse.starburst.pull.allowed-usernames";
        }
        return null;
    }

    /**
     * (a) an image of the operator's registries when it names them ({@code graal.datawarehouse.managed.image-registries},
     * e.g. its proxy project of the Starburst registry), never docker.io. Before DP-1 (2026-11-12) the registry was an
     * operator's, written here.
     */
    static String imageProblem(String image, String property, List<String> registries) {
        if (image == null || image.isBlank()) {
            return property + " is empty";
        }
        if (image.chars().anyMatch(c -> c <= ' ') || image.contains("docker.io")) {
            return property + " is not an image of a registry (never docker.io)";
        }
        if (!graal.systems.system.ImageRegistryAllowlist.underAnyOrUnconstrained(image, registries)) {
            return property + " is not an image of " + String.join(", ", registries);
        }
        return null;
    }

    /** Under the operator's private proxy project of Starburst's registry; never when no prefix is configured. */
    boolean isPrivateStarburstImage(String image) {
        return !this.starburstPullImagePrefix.isEmpty() && image != null && image.startsWith(this.starburstPullImagePrefix);
    }

    /** The licence read at startup, or why it was not. */
    record Licence(String content, String problem) {
        @Override
        public String toString() {
            // Never the licence itself in a log line.
            return problem == null ? "Licence[read]" : "Licence[" + problem + "]";
        }
    }

    /** (b) the licence provided by the operator: a readable, non-empty file (mounted from a platform Secret). */
    static Licence readLicence(String file) {
        if (file == null || file.isBlank()) {
            return new Licence(null, "graal.datawarehouse.starburst.licence-file is empty");
        }
        try {
            Path path = Path.of(file.trim());
            if (!Files.isRegularFile(path) || Files.size(path) == 0 || Files.size(path) > LICENCE_MAX_BYTES) {
                return new Licence(null, "the Starburst licence file is missing, empty or too large");
            }
            return new Licence(Files.readString(path, StandardCharsets.UTF_8), null);
        } catch (IOException | RuntimeException e) {
            return new Licence(null, "the Starburst licence file cannot be read");
        }
    }

    /**
     * The pull secret of a Starburst engine in the tenant's namespace: {@code dw-<sig40(id)>-pull}, EXACTLY (the infra's
     * Kyverno rule admits this name only for an engine pod of the tenant's namespace).
     */
    static String pullSecretName(String dataWarehouseId) {
        return resourceName(dataWarehouseId) + "-pull";
    }

    /**
     * (c) no metastore proxy pulled from docker.io: the Starburst objects are RENDERED here, once, and every image they
     * name must be the configured Harbor image (the legacy deployment added {@code docker.io/graalsystems/meta-proxy}).
     */
    String foreignImageOfStarburst() {
        try {
            DataWarehouse probe = new DataWarehouse();
            probe.setId("00000000-0000-4000-8000-000000000000");
            probe.setType("managed");
            StarburstOptions options = new StarburstOptions();
            options.setNumberWorkers(1);
            probe.setOptions(options);
            Tenant tenant = new Tenant();
            tenant.setId("startup-check");
            InstanceType type = new InstanceType();
            type.setId("startup-check");
            type.setCpus(1);
            type.setMemory(org.springframework.util.unit.DataSize.ofGigabytes(2));
            for (String role : List.of(COORDINATOR, WORKER)) {
                Map<String, Object> root = model(tenant, probe, STARBURST, type, type, 1, "startup-check", this.starburstImage);
                root.put("role", role);
                String rendered = this.freemarkerRenderer.renderFromTemplateAsString("dwh.deployment.yaml.ftl", root);
                for (String image : imagesOf(rendered)) {
                    if (!image.equals(this.starburstImage)) {
                        return "the Starburst deployment names another image than graal.datawarehouse.starburst.image: " + image;
                    }
                }
                if (rendered.contains("meta-proxy")) {
                    return "the Starburst deployment carries a metastore proxy";
                }
            }
            return null;
        } catch (RuntimeException e) {
            return "the Starburst deployment cannot be rendered: " + e.getClass().getSimpleName();
        }
    }

    static List<String> imagesOf(String yaml) {
        List<String> images = new ArrayList<>();
        Matcher m = IMAGE_LINE.matcher(yaml);
        while (m.find()) {
            images.add(m.group(1));
        }
        return images;
    }

    @Override
    public String starburstUnavailable() {
        return this.starburstUnavailable;
    }

    // --- the model -----------------------------------------------------------------------------------------------------

    static String engineOf(DataWarehouse dataWarehouse) {
        if (dataWarehouse.getOptions() instanceof TrinoOptions) {
            return TRINO;
        } else if (dataWarehouse.getOptions() instanceof StarburstOptions) {
            return STARBURST;
        }
        return null;
    }

    /** Service, NetworkPolicy and prefix of every object: a letter first (DNS-1035), 43 characters. */
    public static String resourceName(String dataWarehouseId) {
        return graal.systems.system.DataWarehouseEngines.serviceName(dataWarehouseId);
    }

    static String deploymentName(String dataWarehouseId, String role) {
        return resourceName(dataWarehouseId) + "-" + role;
    }

    static String secretName(String dataWarehouseId) {
        return resourceName(dataWarehouseId) + "-auth";
    }

    static String configName(String dataWarehouseId) {
        return resourceName(dataWarehouseId) + "-config";
    }

    static Map<String, String> labels(Tenant tenant, DataWarehouse dataWarehouse) {
        Map<String, String> labels = new HashMap<>();
        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
        labels.put(KubernetesUtils.DATAWAREHOUSE_ID, dataWarehouse.getId());
        return labels;
    }

    /** The names the Service answers to, the SANs of the certificate (the first one is the host graal-api uses). */
    static List<String> dnsNames(String name, String namespace) {
        return List.of(name + "." + namespace + ".svc", name, name + "." + namespace, name + "." + namespace + ".svc.cluster.local");
    }

    String image(String engine) {
        String image = STARBURST.equals(engine) ? this.starburstImage : this.trinoImage;
        if (imageProblem(image, "image", this.imageRegistries) != null) {
            throw new FeatureDisabledException(STARBURST.equals(engine) ? "datawarehouse.starburst" : "datawarehouse.managed-image");
        }
        return image;
    }

    static String versionOf(String engine, String image, String trinoVersion) {
        if (TRINO.equals(engine)) {
            return trinoVersion;
        }
        String version = KubernetesManagedDatabaseSchedulerAdapter.versionOf(image);
        return version == null ? "unknown" : version;
    }

    static String cpu(InstanceType type) {
        return KubernetesManagedDatabaseSchedulerAdapter.cpu(type);
    }

    static long memoryMi(InstanceType type) {
        long mi = type.getMemory() == null ? FLOOR_MEMORY_MI : type.getMemory().toMegabytes();
        return Math.max(FLOOR_MEMORY_MI, mi);
    }

    static int workersOf(ManagedDataWarehouseOptions options) {
        Integer n = options instanceof TrinoOptions t ? t.getNumberWorkers() : ((StarburstOptions) options).getNumberWorkers();
        return n == null ? 1 : n;
    }

    static String coordinatorTypeOf(ManagedDataWarehouseOptions options) {
        String explicit = options instanceof TrinoOptions t ? t.getCoordinatorInstanceType() : ((StarburstOptions) options).getCoordinatorInstanceType();
        return StringUtils.defaultIfBlank(StringUtils.trimToNull(explicit), StringUtils.trimToNull(options.getInstanceType()));
    }

    static String workerTypeOf(ManagedDataWarehouseOptions options) {
        String explicit = options instanceof TrinoOptions t ? t.getWorkerInstanceType() : ((StarburstOptions) options).getWorkerInstanceType();
        return StringUtils.defaultIfBlank(StringUtils.trimToNull(explicit), coordinatorTypeOf(options));
    }

    Map<String, Object> model(Tenant tenant, DataWarehouse dataWarehouse, String engine, InstanceType coordinator, InstanceType worker,
                              int workers, String namespace, String image) {
        String name = resourceName(dataWarehouse.getId());
        Map<String, Object> root = new HashMap<>();
        root.put("tenant", tenant);
        root.put("dataWarehouse", dataWarehouse);
        root.put("engine", engine);
        root.put("name", name);
        root.put("namespace", namespace);
        root.put("secretName", secretName(dataWarehouse.getId()));
        root.put("configName", configName(dataWarehouse.getId()));
        root.put("image", image);
        root.put("replicas", 0);
        root.put("workers", workers);
        root.put("httpPort", HTTP_PORT);
        root.put("httpsPort", HTTPS_PORT);
        root.put("username", READ_ONLY_USER);
        root.put("catalog", CATALOG);
        root.put("clientLabel", KubernetesManagedDatabaseSchedulerAdapter.CLIENT_LABEL);
        root.put("confDir", STARBURST.equals(engine) ? "/etc/starburst" : "/etc/trino");
        if (STARBURST.equals(engine) && this.starburstPullAuth != null && isPrivateStarburstImage(image)) {
            root.put("pullSecretName", pullSecretName(dataWarehouse.getId()));
        }
        root.put("coordinatorInstanceType", coordinator.getId());
        root.put("coordinatorCpu", cpu(coordinator));
        root.put("coordinatorMemoryMi", memoryMi(coordinator));
        root.put("workerInstanceType", worker.getId());
        root.put("workerCpu", cpu(worker));
        root.put("workerMemoryMi", memoryMi(worker));
        root.put("podFsGroup", RUN_AS_USER);
        root.put("runAsUser", RUN_AS_USER);
        root.put("runNamespace", this.namespaceUtils.getRunNamespace(tenant));
        root.put("platformNamespace", this.runNetworkPolicies.platformNamespace());
        root.put("platformApiLabels", this.runNetworkPolicies.platformApiLabels());
        root.put("dnsNamespace", this.runNetworkPolicies.dnsNamespace());
        return root;
    }

    /** For the tests: the model of one role, without a cluster. */
    Map<String, Object> modelFor(Tenant tenant, DataWarehouse dataWarehouse, InstanceType coordinator, InstanceType worker, String namespace, String role) {
        String engine = engineOf(dataWarehouse);
        Map<String, Object> root = model(tenant, dataWarehouse, engine, coordinator, worker,
                workersOf((ManagedDataWarehouseOptions) dataWarehouse.getOptions()), namespace, image(engine));
        root.put("role", role);
        return root;
    }

    // --- the port --------------------------------------------------------------------------------------------------------

    private Mono<KubernetesTarget> deployableTarget(Tenant tenant, DataWarehouse dataWarehouse) {
        if (StringUtils.isBlank(dataWarehouse.getInfrastructureId())) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"));
        }
        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, dataWarehouse.getInfrastructureId())
                .switchIfEmpty(Mono.error(StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.wrapAsException(dataWarehouse.getInfrastructureId())))
                .flatMap(infrastructure -> {
                    Optional<InternalException> refused = RelayedWorkloads.managedDatabaseRefusal(tenant, infrastructure, this.namespaceUtils);
                    return refused.isPresent() ? Mono.<KubernetesTarget>error(refused.get()) : Mono.just((KubernetesTarget) infrastructure.getTarget());
                });
    }

    private Mono<Map<String, InstanceType>> instanceTypes(Tenant tenant, ManagedDataWarehouseOptions options) {
        return this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(InstanceType::getId)
                .flatMap(types -> {
                    for (String id : List.of(coordinatorTypeOf(options), workerTypeOf(options))) {
                        if (!types.containsKey(id)) {
                            return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("instance_type", "a known instance type", id));
                        }
                    }
                    return Mono.just(types);
                });
    }

    /** The {@code hive} catalog of a dedicated Trino (ADR 0106, lot H2c); absent from tests that build the adapter. */
    private DedicatedHiveCatalogs hiveCatalogs;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setHiveCatalogs(DedicatedHiveCatalogs hiveCatalogs) {
        this.hiveCatalogs = hiveCatalogs;
    }

    /** The {@code iceberg} catalog of the tenant's lake (ADR 0104, lot 2); absent from tests that build the adapter. */
    private DedicatedEngineCatalogAdapter icebergCatalogs;

    /** Records what a restarted engine was configured with (ADR 0133); absent from tests that build the adapter. */
    private org.springframework.beans.factory.ObjectProvider<DataWarehouseRepositoryAdapter> warehouses;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setWarehouses(org.springframework.beans.factory.ObjectProvider<DataWarehouseRepositoryAdapter> warehouses) {
        this.warehouses = warehouses;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setIcebergCatalogs(DedicatedEngineCatalogAdapter icebergCatalogs) {
        this.icebergCatalogs = icebergCatalogs;
    }

    private Mono<Optional<DedicatedEngineCatalogAdapter.Resolved>> icebergCatalog(Tenant tenant, DataWarehouse dataWarehouse) {
        return this.icebergCatalogs == null ? Mono.just(Optional.empty()) : this.icebergCatalogs.resolve(tenant, dataWarehouse.getId());
    }

    private static graal.systems.system.HiveCatalog hiveCatalogOf(ManagedDataWarehouseOptions options) {
        return options instanceof TrinoOptions t ? t.getHiveCatalog() : null;
    }

    /** The resolved {@code hive} catalog, or empty (no catalog); {@code authorize}: the requester's permission first. */
    private Mono<Optional<DedicatedHiveCatalogs.Resolved>> hiveCatalog(Tenant tenant, ManagedDataWarehouseOptions options, boolean authorize) {
        graal.systems.system.HiveCatalog catalog = hiveCatalogOf(options);
        if (catalog == null) {
            return Mono.just(Optional.empty());
        }
        if (this.hiveCatalogs == null) {
            return Mono.error(new FeatureDisabledException("datawarehouse.hive-catalog"));
        }
        return (authorize ? this.hiveCatalogs.authorizeAndResolve(tenant, catalog) : this.hiveCatalogs.resolve(tenant, catalog))
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty());
    }

    @Override
    public Mono<Void> prepare(Tenant tenant, DataWarehouse dataWarehouse) {
        String engine = engineOf(dataWarehouse);
        if (engine == null) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("unsupported dedicated engine"));
        }
        if (STARBURST.equals(engine) && this.starburstUnavailable != null) {
            return Mono.error(new FeatureDisabledException("datawarehouse.starburst"));
        }
        ManagedDataWarehouseOptions options = (ManagedDataWarehouseOptions) dataWarehouse.getOptions();
        String image;
        try {
            image = image(engine);
        } catch (RuntimeException e) {
            return Mono.error(e);
        }
        if (!this.runNetworkPolicies.isEnabled()) {
            // Without NetworkPolicy nothing isolates the engine: refuse (501) rather than deploy it open.
            return Mono.error(new FeatureDisabledException("datawarehouse.managed-network-policy"));
        }
        if (coordinatorTypeOf(options) == null) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("instance_type"));
        }
        int workers = workersOf(options);
        if (workers < 0 || workers > this.maxWorkers) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                    "number_workers must be between 0 and " + this.maxWorkers));
        }
        if (STARBURST.equals(engine) && options instanceof StarburstOptions && hiveCatalogOf(options) != null) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("hive_catalog is served by a dedicated trino only"));
        }
        return deployableTarget(tenant, dataWarehouse)
                .flatMap(target -> instanceTypes(tenant, options).thenReturn(target))
                // the hive catalog (ADR 0106, H2c): permission on the project, connections, Kerberos identity — before any object
                .flatMap(target -> hiveCatalog(tenant, options, true).thenReturn(target))
                .map(target -> {
                    // What the server decides: the caller chooses neither the host, nor the port, nor the account,
                    // nor the certificate, nor (Starburst) the licence.
                    String namespace = NamespaceUtils.targetNamespace(target);
                    String name = resourceName(dataWarehouse.getId());
                    options.setHost(dnsNames(name, namespace).get(0));
                    options.setPort(HTTPS_PORT);
                    options.setTlsCertificate(null);
                    options.setInstanceType(coordinatorTypeOf(options));
                    if (options instanceof TrinoOptions t) {
                        t.setNumberWorkers(workers);
                        t.setCoordinatorInstanceType(coordinatorTypeOf(options));
                        t.setWorkerInstanceType(workerTypeOf(options));
                        t.setConf(null);
                    } else if (options instanceof StarburstOptions s) {
                        s.setNumberWorkers(workers);
                        s.setCoordinatorInstanceType(coordinatorTypeOf(options));
                        s.setWorkerInstanceType(workerTypeOf(options));
                        s.setLicence(null);
                        s.setDatabaseInstanceType(null);
                        s.setDatabaseType(null);
                        s.setConf(null);
                    }
                    options.setEnv(new HashMap<>());
                    dataWarehouse.setUsername(READ_ONLY_USER);
                    dataWarehouse.setVersion(versionOf(engine, image, this.trinoVersion));
                    return target;
                })
                .then();
    }

    @Override
    public Mono<DataWarehouse> create(Tenant tenant, DataWarehouse dataWarehouse, String readOnlyPassword) {
        if (readOnlyPassword == null || readOnlyPassword.isBlank()) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("read_only_password"));
        }
        String engine = engineOf(dataWarehouse);
        ManagedDataWarehouseOptions options = (ManagedDataWarehouseOptions) dataWarehouse.getOptions();
        return Mono.zip(deployableTarget(tenant, dataWarehouse), instanceTypes(tenant, options), hiveCatalog(tenant, options, false),
                        icebergCatalog(tenant, dataWarehouse))
                .flatMap(t2 -> this.kubernetesClientFactory.usingKubeClient(t2.getT1(), client -> {
                    String namespace = NamespaceUtils.targetNamespace(t2.getT1());
                    SelfSignedCertificate certificate = SelfSignedCertificate.generate(
                            dnsNames(resourceName(dataWarehouse.getId()), namespace), Instant.now());
                    Map<String, Object> root = model(tenant, dataWarehouse, engine, t2.getT2().get(coordinatorTypeOf(options)),
                            t2.getT2().get(workerTypeOf(options)), workersOf(options), namespace, image(engine));
                    Map<String, String> secret = secretData(engine, readOnlyPassword, certificate);
                    t2.getT3().ifPresent(hive -> withHiveCatalog(root, secret, hive, graal.systems.core.net.DestinationPolicy.of(this.connectionsAllowedCidrs),
                            graal.systems.system.KerberosKdcs.clusterAddresses(this.kerberosClusterCidrs)));
                    t2.getT4().ifPresent(iceberg -> withIcebergCatalog(root, secret, forEngine(engine, iceberg)));
                    dataWarehouse.setEngineDecisions(root.containsKey("decisions"));
                    deploy(client, namespace, root, tenant, dataWarehouse, secret,
                            t2.getT4().map(KubernetesManagedSqlEngineSchedulerAdapter::storageAddresses).orElse(List.of()));
                    // Public: graal-api pins it (chain and host name), a client of the tenant can too.
                    options.setTlsCertificate(certificate.certificatePem());
                    return dataWarehouse;
                }).subscribeOn(Schedulers.boundedElastic()))
                // the engine's own principal in Polaris: AFTER the objects exist, before anyone can use the engine
                .flatMap(created -> ensureEnginePrincipal(tenant, dataWarehouse).thenReturn(created));
    }

    private Mono<Void> ensureEnginePrincipal(Tenant tenant, DataWarehouse dataWarehouse) {
        return this.icebergCatalogs == null ? Mono.empty() : this.icebergCatalogs.ensurePrincipal(tenant, dataWarehouse.getId());
    }

    /**
     * The {@code iceberg} catalog (ADR 0104, lot 2) into the model and the Secret: the configuration, the
     * {@code client_id:client_secret} of the engine's principal, and the write account ({@code graal_writer} and the
     * read-only {@code graal_reader}, bcrypt hashes only) added to the password file. The addresses of the storage go into
     * a policy of their own ({@link EngineStoragePolicies}).
     */
    static void withIcebergCatalog(Map<String, Object> root, Map<String, String> secret, DedicatedEngineCatalogAdapter.Resolved iceberg) {
        root.put("iceberg", iceberg.model());
        secret.put(DedicatedEngineCatalogAdapter.CREDENTIAL_KEY, b64(iceberg.credential()));
        BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder(BCryptPasswordEncoder.BCryptVersion.$2Y, 10);
        String passwords = new String(Base64.getDecoder().decode(secret.get("password.db")), StandardCharsets.UTF_8);
        secret.put("password.db", b64(passwords + DedicatedEngineCatalogAdapter.WRITER_USER + ":" + bcrypt.encode(iceberg.writerPassword()) + "\n"
                + DedicatedEngineCatalogAdapter.READER_USER + ":" + bcrypt.encode(iceberg.readerPassword()) + "\n"));
        if (iceberg.decisions() != null) {
            root.put("decisions", Map.of("url", iceberg.decisions().url(), "metadata", iceberg.decisions().metadata()));
            secret.put(DedicatedEngineCatalogAdapter.DECISIONS_KEY, b64(opaContext(iceberg.decisions())));
        }
    }

    /** The content of {@code opa.context-file}: the engine copies it into the body of each question. */
    private static String opaContext(DedicatedEngineCatalogAdapter.Decisions decisions) {
        return "graal.key=" + decisions.key() + "\n";
    }

    /** Only a Trino asks graal-api before reading: graal-api reads the lake through no other engine (ADR 0133). */
    private static DedicatedEngineCatalogAdapter.Resolved forEngine(String engine, DedicatedEngineCatalogAdapter.Resolved iceberg) {
        return TRINO.equals(engine) ? iceberg : iceberg.withoutDecisions();
    }

    /**
     * The {@code hive} catalog (ADR 0106, lot H2c) into the model and the Secret: the configuration, the egress towards the
     * metastore, its KDC and HDFS (resolved to /32 at deployment), and the keytab (already base64) under its own key.
     */
    static void withHiveCatalog(Map<String, Object> root, Map<String, String> secret, DedicatedHiveCatalogs.Resolved hive) {
        withHiveCatalog(root, secret, hive, graal.systems.core.net.DestinationPolicy.STRICT);
    }

    /** The same; the KDCs of a DECLARED realm (ADR 0114, K2) under the destination policy {@code kdcPolicy}. */
    static void withHiveCatalog(Map<String, Object> root, Map<String, String> secret, DedicatedHiveCatalogs.Resolved hive,
                                graal.systems.core.net.DestinationPolicy kdcPolicy) {
        withHiveCatalog(root, secret, hive, kdcPolicy, graal.systems.system.KerberosKdcs.clusterAddresses(null));
    }

    /** The same; and the cluster CIDRs that no KDC of a declared realm targets (review K2/K4, minor 4). */
    static void withHiveCatalog(Map<String, Object> root, Map<String, String> secret, DedicatedHiveCatalogs.Resolved hive,
                                graal.systems.core.net.DestinationPolicy kdcPolicy, java.util.function.Predicate<java.net.InetAddress> clusterAddress) {
        root.put("hive", hive.model());
        List<Map<String, Object>> egress = new java.util.ArrayList<>(LowCodeEgress.resolve(hive.destinations(),
                message -> StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(message), "dedicated engine hive catalog"));
        egress.addAll(KerberosRealmEgress.resolve(hive.realmKdcs(), kdcPolicy, clusterAddress,
                message -> StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(message)));
        root.put("hiveEgress", egress);
        if (hive.keytab() != null) {
            secret.put(DedicatedHiveCatalogs.KEYTAB_KEY, hive.keytab());
        }
    }

    /** The Secret of the namespace: no cleartext password, only its bcrypt hash ({@code $2y$}, cost 10, as Trino wants). */
    Map<String, String> secretData(String engine, String readOnlyPassword, SelfSignedCertificate certificate) {
        BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder(BCryptPasswordEncoder.BCryptVersion.$2Y, 10);
        byte[] shared = new byte[48];
        RANDOM.nextBytes(shared);
        Map<String, String> data = new LinkedHashMap<>();
        data.put("password.db", b64(READ_ONLY_USER + ":" + bcrypt.encode(readOnlyPassword) + "\n"));
        data.put("keystore.pem", b64(certificate.keystorePem()));
        data.put("shared-secret", b64(Base64.getEncoder().encodeToString(shared)));
        if (STARBURST.equals(engine)) {
            data.put("starburstdata.license", b64(this.starburstLicence));
        }
        return data;
    }

    private static String b64(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Coordinator at ZERO replica, then everything it owns (NetworkPolicy first), then the workers (zero), then the
     * replicas: no pod of the engine before its NetworkPolicy. A failure removes what was created.
     */
    void deploy(KubernetesClient client, String namespace, Map<String, Object> root, Tenant tenant, DataWarehouse dataWarehouse,
                Map<String, String> secretData, List<Map<String, Object>> storage) {
        String id = dataWarehouse.getId();
        int workers = (int) root.get("workers");
        try {
            root.put("role", COORDINATOR);
            Deployment coordinator = client.apps().deployments().inNamespace(namespace)
                    .load(this.freemarkerRenderer.renderFromTemplate("dwh.deployment.yaml.ftl", root)).item();
            Deployment created = client.apps().deployments().inNamespace(namespace).resource(coordinator).create();
            OwnerReference owner = ownerOf(created);

            NetworkPolicy policy = Serialization.unmarshal(
                    this.freemarkerRenderer.renderFromTemplateAsString("dwh.network-policies.yaml.ftl", root), NetworkPolicy.class);
            policy.getMetadata().setOwnerReferences(List.of(owner));
            client.network().v1().networkPolicies().inNamespace(namespace).resource(policy).create();
            if (!storage.isEmpty()) {
                client.network().v1().networkPolicies().inNamespace(namespace)
                        .resource(EngineStoragePolicies.policy(tenant, dataWarehouse, namespace, storage, owner)).create();
            }

            ConfigMap config = Serialization.unmarshal(
                    this.freemarkerRenderer.renderFromTemplateAsString("dwh.configmap.yaml.ftl", root), ConfigMap.class);
            config.getMetadata().setOwnerReferences(List.of(owner));
            client.configMaps().inNamespace(namespace).resource(config).create();

            Secret secret = new SecretBuilder()
                    .withNewMetadata()
                    .withName(secretName(id))
                    .withNamespace(namespace)
                    .withLabels(labels(tenant, dataWarehouse))
                    .withOwnerReferences(owner)
                    .endMetadata()
                    .withType("Opaque")
                    .withData(secretData)
                    .build();
            client.secrets().inNamespace(namespace).resource(secret).create();

            if (root.get("pullSecretName") != null) {
                // The pull secret of the private Harbor proxy project of Starburst (the pods only start at the scale below).
                client.secrets().inNamespace(namespace).resource(new SecretBuilder()
                        .withNewMetadata()
                        .withName(pullSecretName(id))
                        .withNamespace(namespace)
                        .withLabels(labels(tenant, dataWarehouse))
                        .withOwnerReferences(owner)
                        .endMetadata()
                        .withType("kubernetes.io/dockerconfigjson")
                        .withData(Map.of(".dockerconfigjson", b64(RegistryPullSecret.dockerConfigJson(this.starburstPullAuth))))
                        .build()).create();
            }

            Service service = Serialization.unmarshal(
                    this.freemarkerRenderer.renderFromTemplateAsString("dwh.service.yaml.ftl", root), Service.class);
            service.getMetadata().setOwnerReferences(List.of(owner));
            client.services().inNamespace(namespace).resource(service).create();

            if (workers > 0) {
                root.put("role", WORKER);
                Deployment worker = client.apps().deployments().inNamespace(namespace)
                        .load(this.freemarkerRenderer.renderFromTemplate("dwh.deployment.yaml.ftl", root)).item();
                worker.getMetadata().setOwnerReferences(List.of(owner));
                client.apps().deployments().inNamespace(namespace).resource(worker).create();
            }
            scale(client, namespace, id, 1, workers);
        } catch (RuntimeException e) {
            log.error("Dedicated SQL warehouse {}: incomplete deployment, its objects are removed", id, e);
            try {
                removeObjects(client, namespace, id);
            } catch (RuntimeException cleanup) {
                log.error("Dedicated SQL warehouse {}: cleanup impossible", id, cleanup);
            }
            throw e;
        }
    }

    private static OwnerReference ownerOf(Deployment coordinator) {
        return new OwnerReferenceBuilder().withApiVersion("apps/v1").withKind("Deployment")
                .withName(coordinator.getMetadata().getName()).withUid(coordinator.getMetadata().getUid()).build();
    }

    /** Every object, BY NAME (the Role lists no Secret), the policies by label; absent objects are fine. */
    static void removeObjects(KubernetesClient client, String namespace, String dataWarehouseId) {
        for (String role : List.of(WORKER, COORDINATOR)) {
            client.apps().deployments().inNamespace(namespace).withName(deploymentName(dataWarehouseId, role))
                    .withPropagationPolicy(DeletionPropagation.BACKGROUND).delete();
        }
        client.services().inNamespace(namespace).withName(resourceName(dataWarehouseId)).delete();
        client.configMaps().inNamespace(namespace).withName(configName(dataWarehouseId)).delete();
        client.secrets().inNamespace(namespace).withName(secretName(dataWarehouseId)).delete();
        client.secrets().inNamespace(namespace).withName(pullSecretName(dataWarehouseId)).delete();
        KubernetesUtils.deleteEach(client.network().v1().networkPolicies().inNamespace(namespace),
                Map.of(KubernetesUtils.DATAWAREHOUSE_ID, dataWarehouseId));
    }

    /** Where the storage of the lake answers now; an unknown name, or a refused address: 400 {@code DATAWAREHOUSE_INVALID}. */
    private static List<Map<String, Object>> storageAddresses(DedicatedEngineCatalogAdapter.Resolved lake) {
        return lake.destinations().stream().flatMap(destination -> LowCodeEgress.addresses(destination,
                message -> StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(message), "dedicated engine iceberg catalog").stream()).toList();
    }

    @Override
    public Mono<Boolean> followStorage(Tenant tenant, DataWarehouse dataWarehouse) {
        return icebergCatalog(tenant, dataWarehouse)
                .filter(Optional::isPresent)
                .flatMap(lake -> existingTarget(tenant, dataWarehouse)
                        .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client ->
                                        followStorage(client, NamespaceUtils.targetNamespace(target), tenant, dataWarehouse, lake.get(), Instant.now()))
                                .subscribeOn(Schedulers.boundedElastic())))
                .defaultIfEmpty(false);
    }

    static boolean followStorage(KubernetesClient client, String namespace, Tenant tenant, DataWarehouse dataWarehouse,
                                 DedicatedEngineCatalogAdapter.Resolved lake, Instant now) {
        String engine = resourceName(dataWarehouse.getId());
        List<Map<String, Object>> addresses = storageAddresses(lake);
        var policies = client.network().v1().networkPolicies().inNamespace(namespace);
        EngineStoragePolicies.Change change = EngineStoragePolicies.change(engine, addresses,
                policies.withLabels(labels(tenant, dataWarehouse)).list().getItems(), now);
        change.over().forEach(name -> policies.withName(name).delete());
        Deployment coordinator = change.open() && readsThisStorage(client, namespace, dataWarehouse.getId(), lake)
                ? client.apps().deployments().inNamespace(namespace).withName(deploymentName(dataWarehouse.getId(), COORDINATOR)).get() : null;
        if (coordinator == null) {
            return false;
        }
        policies.resource(EngineStoragePolicies.policy(tenant, dataWarehouse, namespace, addresses, ownerOf(coordinator))).create();
        log.info("Dedicated SQL engine {}: its storage {} answers at {}, opened", dataWarehouse.getId(), lake.destinations(),
                EngineStoragePolicies.opened(addresses));
        return true;
    }

    /** The storage its configuration names: an engine without the lake, or set up for a former storage, keeps its rules. */
    private static boolean readsThisStorage(KubernetesClient client, String namespace, String dataWarehouseId,
                                            DedicatedEngineCatalogAdapter.Resolved lake) {
        ConfigMap config = client.configMaps().inNamespace(namespace).withName(configName(dataWarehouseId)).get();
        String catalog = config == null || config.getData() == null ? null : config.getData().get(EngineConfiguration.LAKE);
        return catalog != null && catalog.lines().anyMatch(("s3.endpoint=" + lake.model().get("s3Endpoint"))::equals);
    }

    /** {@code spec.replicas} by PATCH (the Role grants patch on deployments, not the scale subresource nor update). */
    static int scale(KubernetesClient client, String namespace, String dataWarehouseId, int coordinator, int workers) {
        int scaled = 0;
        for (String role : List.of(COORDINATOR, WORKER)) {
            int replicas = COORDINATOR.equals(role) ? coordinator : workers;
            Deployment existing = client.apps().deployments().inNamespace(namespace).withName(deploymentName(dataWarehouseId, role)).get();
            if (existing == null) {
                continue;
            }
            client.apps().deployments().inNamespace(namespace).withName(deploymentName(dataWarehouseId, role))
                    .patch(io.fabric8.kubernetes.client.dsl.base.PatchContext.of(io.fabric8.kubernetes.client.dsl.base.PatchType.JSON_MERGE),
                            "{\"spec\":{\"replicas\":" + replicas + "}}");
            scaled++;
        }
        return scaled;
    }

    /**
     * The cluster of an engine already created, with the rule of its creation applied AGAIN before any call (security
     * review of #439): an infrastructure that has since become untrusted, shared, or pointed at the run namespace is
     * refused by name, graal-api does not reach it. Empty: no infrastructure (nothing was ever deployed).
     */
    private Mono<KubernetesTarget> existingTarget(Tenant tenant, DataWarehouse dataWarehouse) {
        return allowedTarget(tenant, dataWarehouse, Mono.defer(() ->
                this.infrastructureManagerInputPort.findInfrastructureById(tenant, dataWarehouse.getInfrastructureId())));
    }

    /** {@link #existingTarget} for what reads, stops or deletes the engine. */
    private Mono<KubernetesTarget> targetInUse(Tenant tenant, DataWarehouse dataWarehouse) {
        return allowedTarget(tenant, dataWarehouse, Mono.defer(() ->
                InfrastructureInUse.find(this.infrastructureManagerInputPort, tenant, dataWarehouse.getInfrastructureId())));
    }

    private Mono<KubernetesTarget> allowedTarget(Tenant tenant, DataWarehouse dataWarehouse, Mono<Infrastructure> where) {
        if (StringUtils.isBlank(dataWarehouse.getInfrastructureId())) {
            return Mono.empty();
        }
        return where
                .flatMap(infrastructure -> {
                    Optional<InternalException> refused = RelayedWorkloads.managedDatabaseRefusal(tenant, infrastructure, this.namespaceUtils);
                    return refused.isPresent() ? Mono.<KubernetesTarget>error(refused.get()) : Mono.just((KubernetesTarget) infrastructure.getTarget());
                });
    }

    /**
     * Deleting the row, or reading a state, never reaches a cluster the rule now refuses: the objects stay where they are
     * (the tenant controls that cluster), the refusal is said once at WARN.
     */
    private Mono<KubernetesTarget> reachableTargetOrNothing(Tenant tenant, DataWarehouse dataWarehouse, String gesture) {
        return targetInUse(tenant, dataWarehouse)
                .onErrorResume(InternalException.class, e -> {
                    log.warn("Warehouse {}: {} without touching the cluster, infrastructure {} is no longer allowed ({})",
                            dataWarehouse.getId(), gesture, dataWarehouse.getInfrastructureId(), e.getMessage());
                    return Mono.empty();
                });
    }

    private Mono<Void> scale(Tenant tenant, DataWarehouse dataWarehouse, boolean start) {
        ManagedDataWarehouseOptions options = (ManagedDataWarehouseOptions) dataWarehouse.getOptions();
        return (start ? existingTarget(tenant, dataWarehouse) : targetInUse(tenant, dataWarehouse))
                .switchIfEmpty(Mono.error(StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(dataWarehouse.getId())))
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client ->
                        scale(client, NamespaceUtils.targetNamespace(target), dataWarehouse.getId(), start ? 1 : 0, start ? workersOf(options) : 0))
                        .subscribeOn(Schedulers.boundedElastic()))
                .flatMap(count -> count == 0
                        ? Mono.<Void>error(StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(dataWarehouse.getId()))
                        : Mono.<Void>empty());
    }

    @Override
    public Mono<Void> start(Tenant tenant, DataWarehouse dataWarehouse, Mono<String> readOnlyPassword) {
        return ensureEnginePrincipal(tenant, dataWarehouse)
                .then(Mono.defer(() -> rotateCredentialIfStopped(tenant, dataWarehouse, readOnlyPassword)))
                .then(openStorage(tenant, dataWarehouse))
                .then(Mono.defer(() -> scale(tenant, dataWarehouse, true)));
    }

    /**
     * Nobody followed the storage of a stopped engine, and an engine that restarts may name another one than before. It
     * starts without its storage all the same: the next pass opens it.
     */
    private Mono<Void> openStorage(Tenant tenant, DataWarehouse dataWarehouse) {
        return Mono.defer(() -> followStorage(tenant, dataWarehouse)).onErrorResume(e -> {
            log.warn("Dedicated SQL engine {}: started, the address of its storage is not opened yet ({})", dataWarehouse.getId(), e.toString());
            return Mono.empty();
        }).then();
    }

    /**
     * ADR 0113 review, point 4, and suite 2: an engine that is STOPPED (coordinator at 0 replicas) gets a new generation of
     * its secrets and its Secret rewritten before it comes back — the Polaris credential AND {@code password.db}
     * ({@code graal_writer} and {@code graal_reader} follow the generation); the previous ones are refused from then on.
     * Without the Iceberg catalog: nothing to do. A running engine is rotated by {@link #rotate} only.
     */
    private Mono<Void> rotateCredentialIfStopped(Tenant tenant, DataWarehouse dataWarehouse, Mono<String> readOnlyPassword) {
        if (this.icebergCatalogs == null) {
            return Mono.empty();
        }
        return existingTarget(tenant, dataWarehouse)
                .flatMap(target -> coordinatorReplicas(target, dataWarehouse)
                        .filter(replicas -> replicas == 0)
                        .flatMap(stopped -> rewriteSecret(tenant, dataWarehouse, target, readOnlyPassword)))
                .then();
    }

    /** The replicas wanted for the coordinator ({@code null} counts as 1, Kubernetes' default) ; empty without coordinator. */
    private Mono<Integer> coordinatorReplicas(KubernetesTarget target, DataWarehouse dataWarehouse) {
        return this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    Deployment coordinator = client.apps().deployments().inNamespace(NamespaceUtils.targetNamespace(target))
                            .withName(deploymentName(dataWarehouse.getId(), COORDINATOR)).get();
                    if (coordinator == null) {
                        return -1;
                    }
                    Integer replicas = coordinator.getSpec() == null ? null : coordinator.getSpec().getReplicas();
                    return replicas == null ? 1 : replicas;
                }).subscribeOn(Schedulers.boundedElastic())
                .filter(replicas -> replicas >= 0);
    }

    /**
     * The read-only password opened FIRST (nothing is raised if the vault fails), then the generation raised
     * ({@link DedicatedEngineCatalogAdapter#rotate}), then the Secret rewritten by a JSON merge patch on its two keys:
     * {@code iceberg-credential} and the whole {@code password.db} ({@code graal_ro}, {@code graal_writer},
     * {@code graal_reader}, bcrypt only). Empty when the platform does not serve the lake.
     */
    private Mono<Boolean> rewriteSecret(Tenant tenant, DataWarehouse dataWarehouse, KubernetesTarget target, Mono<String> readOnlyPassword) {
        return rewriteSecret(tenant, dataWarehouse, target, readOnlyPassword, null);
    }

    /**
     * With {@code expected} (rotation of a RUNNING engine, review of 2026-11-11): the generation is raised only if it still
     * is {@code expected} (else 409 {@code DATAWAREHOUSE_ROTATION_IN_PROGRESS}), and put back to {@code expected} when the
     * Secret cannot be rewritten — the engine keeps serving under its current secrets instead of being cut off.
     */
    private Mono<Boolean> rewriteSecret(Tenant tenant, DataWarehouse dataWarehouse, KubernetesTarget target, Mono<String> readOnlyPassword,
                                        Integer expected) {
        String id = dataWarehouse.getId();
        return readOnlyPassword
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.DATAWAREHOUSE_UNAVAILABLE.wrapAsException(id,
                        "read-only password unavailable")))
                .flatMap(ro -> (expected == null ? this.icebergCatalogs.rotate(tenant, id) : this.icebergCatalogs.rotate(tenant, id, expected))
                        .flatMap(resolved -> resolved.isEmpty() ? Mono.<Boolean>empty()
                                : this.kubernetesClientFactory.usingKubeClient(target, client -> {
                                    client.secrets().inNamespace(NamespaceUtils.targetNamespace(target)).withName(secretName(id))
                                            .patch(io.fabric8.kubernetes.client.dsl.base.PatchContext.of(io.fabric8.kubernetes.client.dsl.base.PatchType.JSON_MERGE),
                                                    rotatedSecretPatch(ro, forEngine(engineOf(dataWarehouse), resolved.get())));
                                    return Boolean.TRUE;
                                }).subscribeOn(Schedulers.boundedElastic())
                                // The generation goes back only while the Secret still holds the previous one.
                                .onErrorResume(e -> expected == null ? Mono.error(e)
                                        : this.icebergCatalogs.restoreGeneration(tenant, id, expected + 1, expected)
                                        .doOnSuccess(v -> log.warn("Data warehouse {}: Secret not rewritten, generation put back to {}", id, expected))
                                        .then(Mono.error(e)))
                                // The Secret first: what it gains is not referenced until the configuration is. Once it is
                                // written the generation stays: the engine picks its new passwords up by itself.
                                .flatMap(patched -> reconfigure(tenant, dataWarehouse, target, forEngine(engineOf(dataWarehouse), resolved.get())))));
    }

    /**
     * ADR 0133, point 7: an engine that restarts takes today's access rules and addresses ({@link EngineConfiguration}).
     * It starts, or stops, asking graal-api before each read, and the warehouse records it. Until both are done, graal-api
     * and the engine disagree, and every read is refused: the engine denies the impersonation, or denies the account that
     * does not take one.
     */
    private Mono<Boolean> reconfigure(Tenant tenant, DataWarehouse dataWarehouse, KubernetesTarget target,
                                      DedicatedEngineCatalogAdapter.Resolved iceberg) {
        ManagedDataWarehouseOptions options = (ManagedDataWarehouseOptions) dataWarehouse.getOptions();
        String engine = engineOf(dataWarehouse);
        String id = dataWarehouse.getId();
        String namespace = NamespaceUtils.targetNamespace(target);
        DataWarehouseRepositoryAdapter repository = this.warehouses == null ? null : this.warehouses.getIfAvailable();
        Mono<Map<String, Object>> today = Mono.zip(instanceTypes(tenant, options), hiveCatalog(tenant, options, false)).map(t -> {
            Map<String, Object> root = model(tenant, dataWarehouse, engine, t.getT1().get(coordinatorTypeOf(options)),
                    t.getT1().get(workerTypeOf(options)), workersOf(options), namespace, image(engine));
            root.put("role", COORDINATOR);
            root.put("iceberg", iceberg.model());
            t.getT2().ifPresent(hive -> root.put("hive", hive.model()));
            if (iceberg.decisions() != null) {
                root.put("decisions", Map.of("url", iceberg.decisions().url(), "metadata", iceberg.decisions().metadata()));
            }
            return root;
        });
        if ((iceberg.decisions() != null) == dataWarehouse.isEngineDecisions()) {
            // an instance type no longer offered, a hive connection that is gone: no reason to keep the engine from restarting
            today = today.onErrorResume(e -> {
                log.warn("Data warehouse {}: restarted with the configuration it has, today's access rules and addresses cannot be written ({})",
                        id, e.toString());
                return Mono.empty();
            });
        } else if (repository == null) {
            return Mono.error(new IllegalStateException("no warehouse registry to record the configuration of the engine"));
        }
        return today
                .flatMap(root -> this.kubernetesClientFactory.usingKubeClient(target, client -> configure(client, namespace, root, dataWarehouse))
                        .subscribeOn(Schedulers.boundedElastic()))
                .filter(asks -> asks != dataWarehouse.isEngineDecisions())
                .flatMap(asks -> repository.setEngineDecisions(tenant, id, asks)
                        .then(Mono.fromRunnable(() -> dataWarehouse.setEngineDecisions(asks))))
                .thenReturn(true);
    }

    /**
     * Writes what changed, nothing when nothing did, and says whether the engine asks graal-api. The ConfigMap is deleted
     * and created again (the Role grants no patch on it). The volumes of the coordinator name each file they project: they
     * change with the list of its files, and when an engine that starts or stops asking is not recorded as such yet.
     */
    private boolean configure(KubernetesClient client, String namespace, Map<String, Object> root, DataWarehouse dataWarehouse) {
        String id = dataWarehouse.getId();
        String name = deploymentName(id, COORDINATOR);
        Deployment running = client.apps().deployments().inNamespace(namespace).withName(name).get();
        if (running == null) {
            throw StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(id);
        }
        if (!hasTheLake(running)) {
            log.warn("Data warehouse {}: created without the lake, it stays without it: create it again to read the lake", id);
            root.remove("iceberg");
            root.remove("decisions");
        }
        boolean asks = root.containsKey("decisions");
        ConfigMap config = Serialization.unmarshal(
                this.freemarkerRenderer.renderFromTemplateAsString("dwh.configmap.yaml.ftl", root), ConfigMap.class);
        ConfigMap present = client.configMaps().inNamespace(namespace).withName(configName(id)).get();
        Map<String, String> before = present == null || present.getData() == null ? Map.of() : present.getData();
        config.setData(EngineConfiguration.restarted(before, config.getData()));
        boolean sameFiles = config.getData().keySet().equals(before.keySet());
        // rendered before anything is written
        String volumes = sameFiles && asks == dataWarehouse.isEngineDecisions() ? null
                : Serialization.asJson(client.apps().deployments().inNamespace(namespace)
                .load(this.freemarkerRenderer.renderFromTemplate("dwh.deployment.yaml.ftl", root)).item()
                .getSpec().getTemplate().getSpec().getVolumes());

        Set<String> changed = EngineConfiguration.changed(before, config.getData());
        if (!changed.isEmpty()) {
            config.getMetadata().setOwnerReferences(List.of(ownerOf(running)));
            client.configMaps().inNamespace(namespace).withName(configName(id)).delete();
            client.configMaps().inNamespace(namespace).resource(config).create();
            log.info("Data warehouse {}: its configuration follows the platform ({})", id, String.join(", ", changed));
        }
        if (volumes != null) {
            client.apps().deployments().inNamespace(namespace).withName(name)
                    .patch(io.fabric8.kubernetes.client.dsl.base.PatchContext.of(io.fabric8.kubernetes.client.dsl.base.PatchType.JSON_MERGE),
                            "{\"spec\":{\"template\":{\"spec\":{\"volumes\":" + volumes + "}}}}");
        }
        return asks;
    }

    /** Only the creation gives an engine the lake: its pods then carry the credential that the catalog refers to. */
    private static boolean hasTheLake(Deployment coordinator) {
        return coordinator.getSpec().getTemplate().getSpec().getContainers().stream()
                .flatMap(container -> container.getEnv().stream()).anyMatch(env -> "ICEBERG_CREDENTIAL".equals(env.getName()));
    }

    /**
     * A Deployment whose rollout is not finished (the {@code kubectl rollout status} rule): its controller has not seen the
     * last template yet, or pods of an older template remain, or the new ones are not all available. No status: settled.
     */
    static boolean rolloutInProgress(Deployment deployment) {
        if (deployment == null || deployment.getStatus() == null) {
            return false;
        }
        var status = deployment.getStatus();
        Long generation = deployment.getMetadata() == null ? null : deployment.getMetadata().getGeneration();
        if (generation != null && (status.getObservedGeneration() == null || status.getObservedGeneration() < generation)) {
            return true;
        }
        int wanted = deployment.getSpec() == null || deployment.getSpec().getReplicas() == null ? 1 : deployment.getSpec().getReplicas();
        int updated = status.getUpdatedReplicas() == null ? 0 : status.getUpdatedReplicas();
        int total = status.getReplicas() == null ? 0 : status.getReplicas();
        int available = status.getAvailableReplicas() == null ? 0 : status.getAvailableReplicas();
        return updated < wanted || total > updated || available < updated;
    }

    /** 409 while the coordinator or the workers are still restarting (a previous rotation, a start, a resize). */
    private Mono<Void> settled(KubernetesTarget target, String dataWarehouseId) {
        return this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    String namespace = NamespaceUtils.targetNamespace(target);
                    for (String role : List.of(COORDINATOR, WORKER)) {
                        if (rolloutInProgress(client.apps().deployments().inNamespace(namespace).withName(deploymentName(dataWarehouseId, role)).get())) {
                            return Boolean.TRUE;
                        }
                    }
                    return Boolean.FALSE;
                }).subscribeOn(Schedulers.boundedElastic())
                .flatMap(busy -> busy ? Mono.<Void>error(StandardErrorCodes.DATAWAREHOUSE_ROTATION_IN_PROGRESS.conflict(dataWarehouseId))
                        : Mono.<Void>empty());
    }

    /** The JSON merge patch of a rotation: the Polaris credential and the whole password file, base64 only. */
    static String rotatedSecretPatch(String readOnlyPassword, DedicatedEngineCatalogAdapter.Resolved iceberg) {
        BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder(BCryptPasswordEncoder.BCryptVersion.$2Y, 10);
        String passwords = READ_ONLY_USER + ":" + bcrypt.encode(readOnlyPassword) + "\n"
                + DedicatedEngineCatalogAdapter.WRITER_USER + ":" + bcrypt.encode(iceberg.writerPassword()) + "\n"
                + DedicatedEngineCatalogAdapter.READER_USER + ":" + bcrypt.encode(iceberg.readerPassword()) + "\n";
        String context = iceberg.decisions() == null ? ""
                : ",\"" + DedicatedEngineCatalogAdapter.DECISIONS_KEY + "\":\"" + b64(opaContext(iceberg.decisions())) + "\"";
        return "{\"data\":{\"" + DedicatedEngineCatalogAdapter.CREDENTIAL_KEY + "\":\"" + b64(iceberg.credential())
                + "\",\"password.db\":\"" + b64(passwords) + "\"" + context + "}}";
    }

    /** The annotation of the pod template whose change restarts the engine (the one {@code kubectl rollout restart} sets). */
    static final String RESTARTED_AT = "kubectl.kubernetes.io/restartedAt";

    /**
     * ADR 0113, suite 3: a RUNNING dedicated engine wired to the lake. Its lake catalog must be served (else 501
     * {@code datawarehouse.trino-iceberg}), its cluster admitted again (rule of its creation), its coordinator wanted at one
     * replica (else 400). Then the secrets are rotated ({@link #rewriteSecret}) and the coordinator (Recreate) and the
     * workers (RollingUpdate) restarted by a JSON merge patch of their pod template — {@code patch} on Deployments, which the
     * Role already grants (scale). The previous secret and passwords stay valid only on the pods being replaced.
     */
    @Override
    public Mono<Void> rotate(Tenant tenant, DataWarehouse dataWarehouse, Mono<String> readOnlyPassword) {
        if (this.icebergCatalogs == null) {
            return Mono.error(new FeatureDisabledException("datawarehouse.trino-iceberg"));
        }
        return this.icebergCatalogs.resolve(tenant, dataWarehouse.getId())
                .flatMap(served -> served.isEmpty() ? Mono.<KubernetesTarget>error(new FeatureDisabledException("datawarehouse.trino-iceberg"))
                        : existingTarget(tenant, dataWarehouse)
                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(dataWarehouse.getId()))))
                .flatMap(target -> coordinatorReplicas(target, dataWarehouse)
                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(dataWarehouse.getId())))
                        .flatMap(replicas -> replicas < 1
                                ? Mono.<Boolean>error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                                "the engine is stopped: POST /datawarehouses/{id}/start rotates its secrets"))
                                : settled(target, dataWarehouse.getId())
                                .then(this.icebergCatalogs.generation(tenant, dataWarehouse.getId()))
                                .flatMap(current -> rewriteSecret(tenant, dataWarehouse, target, readOnlyPassword, current))
                                .switchIfEmpty(Mono.error(() -> new FeatureDisabledException("datawarehouse.trino-iceberg"))))
                        .flatMap(rotated -> openStorage(tenant, dataWarehouse).then(Mono.defer(() -> restart(target, dataWarehouse.getId())))))
                .then();
    }

    /** A new pod template for the coordinator and the workers (absent workers: nothing); the number of Deployments patched. */
    private Mono<Integer> restart(KubernetesTarget target, String dataWarehouseId) {
        String at = Instant.now().toString();
        return this.kubernetesClientFactory.usingKubeClient(target, client -> {
            String namespace = NamespaceUtils.targetNamespace(target);
            int restarted = 0;
            for (String role : List.of(COORDINATOR, WORKER)) {
                if (client.apps().deployments().inNamespace(namespace).withName(deploymentName(dataWarehouseId, role)).get() == null) {
                    continue;
                }
                client.apps().deployments().inNamespace(namespace).withName(deploymentName(dataWarehouseId, role))
                        .patch(io.fabric8.kubernetes.client.dsl.base.PatchContext.of(io.fabric8.kubernetes.client.dsl.base.PatchType.JSON_MERGE),
                                "{\"spec\":{\"template\":{\"metadata\":{\"annotations\":{\"" + RESTARTED_AT + "\":\"" + at + "\"}}}}}");
                restarted++;
            }
            return restarted;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<Void> stop(Tenant tenant, DataWarehouse dataWarehouse) {
        return scale(tenant, dataWarehouse, false);
    }

    @Override
    public Mono<Void> delete(Tenant tenant, DataWarehouse dataWarehouse) {
        return reachableTargetOrNothing(tenant, dataWarehouse, "suppression")
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    removeObjects(client, NamespaceUtils.targetNamespace(target), dataWarehouse.getId());
                    return Boolean.TRUE;
                }).subscribeOn(Schedulers.boundedElastic()))
                .then(Mono.defer(() -> this.icebergCatalogs == null ? Mono.<Void>empty()
                        : this.icebergCatalogs.dropPrincipal(tenant, dataWarehouse.getId())));
    }

    @Override
    public Mono<String> findStatus(Tenant tenant, DataWarehouse dataWarehouse) {
        return reachableTargetOrNothing(tenant, dataWarehouse, "state")
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    String namespace = NamespaceUtils.targetNamespace(target);
                    Deployment coordinator = client.apps().deployments().inNamespace(namespace)
                            .withName(deploymentName(dataWarehouse.getId(), COORDINATOR)).get();
                    if (coordinator == null) {
                        return "unknown";
                    }
                    List<Pod> pods = client.pods().inNamespace(namespace).withLabels(labels(tenant, dataWarehouse)).list().getItems();
                    return status(coordinator, pods);
                }).subscribeOn(Schedulers.boundedElastic()))
                .defaultIfEmpty("unknown");
    }

    static String status(Deployment coordinator, List<Pod> pods) {
        int wanted = coordinator.getSpec() == null || coordinator.getSpec().getReplicas() == null ? 1 : coordinator.getSpec().getReplicas();
        int ready = coordinator.getStatus() == null || coordinator.getStatus().getReadyReplicas() == null ? 0 : coordinator.getStatus().getReadyReplicas();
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
                if (reason != null && FAILED_REASONS.contains(reason)) {
                    return "failed";
                }
            }
        }
        return ready >= wanted ? "running" : "starting";
    }
}

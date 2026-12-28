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

import graal.systems.core.reactive.Blocking;
import graal.systems.core.lowcode.LowCodeLanguages;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLWriteFeature;
import tools.jackson.dataformat.yaml.YAMLMapper;
import graal.systems.system.Runtime;
import graal.systems.system.*;
import graal.systems.system.adapter.IdentityRepositoryAdapter;
import graal.systems.system.adapter.JobSchedulerAdapter;
import graal.systems.system.adapter.RuntimeRegistryAdapter;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.port.*;
import graal.systems.common.FreemarkerRenderer;
import graal.systems.common.SharedPublicUrlsUtils;
import graal.systems.core.*;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.api.model.batch.v1.JobStatus;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy;
import io.fabric8.kubernetes.api.model.rbac.RoleBinding;
import io.fabric8.kubernetes.api.model.rbac.RoleBindingBuilder;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.util.Pair;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class KubernetesJobSchedulerAdapter implements JobSchedulerAdapter, RuntimeRegistryAdapter,
        graal.systems.system.adapter.YarnContainerSchedulerAdapter {

    /**
     * Bytes read at most per container and per log read, from the cursor: the next read
     * resumes where this one stops.
     */
    static final int LOG_READ_LIMIT_BYTES = 4 * 1024 * 1024;

    public static final String KEY = "key";

    static {
        System.setProperty(Config.KUBERNETES_AUTH_TRYSERVICEACCOUNT_SYSTEM_PROPERTY, "false");
    }

    private final JobManagerInputPort jobManagerInputPort;
    private final KubernetesClientFactory kubernetesClientFactory;
    private final FreemarkerRenderer freemarkerRenderer;
    private final KubernetesUtils kubernetesUtils;
    private final LibraryManagerInputPort libraryManagerInputPort;
    private final SecretManagerInputPort secretManagerInputPort;
    private final DataWarehouseManagerInputPort dataWarehouseManagerInputPort;
    private final InfrastructureManagerInputPort infrastructureManagerInputPort;
    private final DeviceManagerInputPort deviceManagerInputPort;
    private final IdentityRepositoryAdapter identityRepositoryAdapter;
    private final InstanceTypeManagerInputPort instanceTypeManagerInputPort;
    private final NamespaceUtils namespaceUtils;
    private final SharedPublicUrlsUtils sharedPublicUrlsUtils;
    private final NetworkUtils networkUtils;
    private final ObjectMapper objectMapper;
    
    @Value("${keycloak.auth-endpoint-internal}")
    private String authEndpointInternal;

    @Value("${platform.ips}")
    private List<String> platformIps;

    /**
     * The PUBLIC URL of Keycloak, the only one returned to a tenant cluster (counter-review of 2026-10-24, I): a
     * trusted device obtains the token of its identity there; the internal address does not leave the platform.
     */
    @Value("${keycloak.auth-endpoint:}")
    private String authEndpointPublic;

    @Value("${ingress.namespace}")
    private String ingressNamespace;

    @Value("${platform.docker-config-json}")
    private String dockerConfigJson;

    /**
     * A run's Job is born suspended and only resumes once its Secrets are in place ({@link RunJobSuspension}). False
     * by default: resuming requires the {@code patch} verb on {@code jobs} in the {@code graal-scheduler} Role.
     */
    @Setter
    @Value("${" + RunJobSuspension.PROPERTY + ":false}")
    private boolean suspendUntilSecrets;


    /**
     * ServiceAccount of job pods, supplied by the platform. See {@link #prepareServiceAccount}.
     */

    @Setter
    @Value("${graal.run.service-account:graal-runner}")
    private String runnerServiceAccount;

    /**
     * The type → image table (S6, ADR 0016). Injected by FIELD, not by the constructor: the module's
     * tests build the adapter with its 15 positional arguments, and a 16th would make them
     * all fail to compile. The default (NO image, DP-1) only serves those manual
     * constructions; in the application, Spring sets the bean, hence the chart configuration.
     */
    @Setter
    @Autowired
    private RuntimeImageResolver runtimeImageResolver = RuntimeImageResolver.empty();

    /**
     * The API URL as a {@code graal-run} pod reaches it ({@code GRAAL_API_INTERNAL_URL}).
     * Empty ⇒ the tenant metadata ({@code api-endpoint-internal} then {@code api-endpoint}),
     * that is, legacy — which never set them for {@code graal-admin}.
     */
    @Setter
    @Value("${graal.api.internal-url:}")
    private String apiInternalUrl;

    /**
     * ADR 0114, lot K2 (PR 3): the destination policy of the KDCs of a DECLARED realm ({@link
     * KerberosRealmEgress}) — that of graal-api ({@code graal.connections.allowed-cidrs}, empty by default: no
     * private address).
     */
    @Setter
    @Value("${graal.connections.allowed-cidrs:}")
    private String connectionsAllowedCidrs;

    /**
     * Review K2/K4 (minor 4): the cluster CIDRs that no KDC of a declared realm targets
     * ({@code KerberosKdcs#clusterAddresses}).
     */
    @Setter
    @Value("${graal.kerberos.cluster-cidrs:}")
    private String kerberosClusterCidrs;

    /** F9.8 (ADR 0053): OTEL_* variables of the main container. Absent (tests built by hand): nothing. */
    @Autowired(required = false)
    private RunTelemetry runTelemetry;

    /**
     * The run tracking. Injected OPTIONALLY and by field: the module's tests build
     * the adapter with its 15 positional arguments, and the watcher makes no sense without a Spring
     * context. See {@link RunEventWatcher#ensureWatched} for what its absence cost.
     */
    @Setter
    @Autowired(required = false)
    private RunEventWatcher runEventWatcher;

    /**
     * The S3 credentials of a low-code run, taken from the bucket's secret (fix/lowcode-definition,
     * 2026-09-29). By field and lazy, for the same reason as {@link #runtimeImageResolver} (the
     * tests build the adapter by hand) and because buckets depend, remotely, on the
     * scheduler. Absent: a DAG reading S3 receives no credential and its run fails at the
     * first access.
     */
    @Setter
    @Lazy
    @Autowired(required = false)
    private LowCodeS3Credentials lowCodeS3Credentials;

    /** YARN bridge, distributed mode (ADR 0054, phase 2): token key (per-application derivations) and settings. */
    @Value("${graal.yarn.token-key:}")
    private String yarnTokenKey;
    @Value("${graal.yarn.nodes-url:http://graal-yarn-bridge:8031}")
    private String yarnNodesUrl;
    @Value("${graal.yarn.scheduler-address:graal-yarn-bridge:8030}")
    private String yarnSchedulerAddress;

    /**
     * The secrets that a low-code DAG references ({@code ${secret:<id>}}, debt 34). By field and
     * lazy, like {@link #lowCodeS3Credentials}. Absent: a DAG referencing some receives
     * nothing and its run fails at the first read of the variable.
     */
    @Setter
    @Lazy
    @Autowired(required = false)
    private LowCodeSecrets lowCodeSecrets;

    /** Opens the sealed git password of a sas job (SasGitPasswords) for the run's Secret. Injected by setter (ModularityTest refuses an injected field). */
    private graal.systems.core.adapter.TenantSecretStore secretStore;

    @Autowired(required = false)
    public void setSecretStore(graal.systems.core.adapter.TenantSecretStore secretStore) {
        this.secretStore = secretStore;
    }

    /**
     * ADR 0101: the TEMPORARY credentials of a run (libraries, hadoop staging) in place of the tenant's permanent
     * keys. Off by default (and for the tests that build the adapter by hand). Injected by setter.
     */
    private graal.systems.core.storage.sts.RunStorageCredentials runStorageCredentials =
            graal.systems.core.storage.sts.RunStorageCredentials.disabled();

    @Autowired(required = false)
    public void setRunStorageCredentials(graal.systems.core.storage.sts.RunStorageCredentials runStorageCredentials) {
        this.runStorageCredentials = runStorageCredentials == null
                ? graal.systems.core.storage.sts.RunStorageCredentials.disabled() : runStorageCredentials;
    }

    /** Turnkey Sqoop (2026-10-19): the data connection of an apachesqoop job ({@code connection_id}). Injected by setter (ModularityTest). */
    private SqoopConnections sqoopConnections;

    @Lazy
    @Autowired(required = false)
    public void setSqoopConnections(SqoopConnections sqoopConnections) {
        this.sqoopConnections = sqoopConnections;
    }

    /** ADR 0109: the connections BOUND to the job ({@code options.connection_bindings}), as variables of the main container. */
    private ConnectionBindings connectionBindings;

    @Lazy
    @Autowired(required = false)
    public void setConnectionBindings(ConnectionBindings connectionBindings) {
        this.connectionBindings = connectionBindings;
    }

    /** Kerberized HDFS (ADR 0105, lot H1): the keytab of a connection cited by the job, for the kinit init container. */
    private KerberosConnections kerberosConnections;

    @Lazy
    @Autowired(required = false)
    public void setKerberosConnections(KerberosConnections kerberosConnections) {
        this.kerberosConnections = kerberosConnections;
    }

    /** The Hive metastore cited by a Spark job (ADR 0106, lot H2d): the spark_catalog configuration. */
    private HiveMetastoreConnections hiveMetastoreConnections;

    @Lazy
    @Autowired(required = false)
    public void setHiveMetastoreConnections(HiveMetastoreConnections hiveMetastoreConnections) {
        this.hiveMetastoreConnections = hiveMetastoreConnections;
    }

    /** The sources of a hadoop-assess run (ADR 0105, lot H6). Injected by setter (ModularityTest). */
    private HadoopAssessSources hadoopAssessSources;

    @Lazy
    @Autowired(required = false)
    public void setHadoopAssessSources(HadoopAssessSources hadoopAssessSources) {
        this.hadoopAssessSources = hadoopAssessSources;
    }

    /** The model of an iceberg-migration run (ADR 0105, lot H4). Injected by setter (ModularityTest). */
    private IcebergMigrationSources icebergMigrationSources;

    @Lazy
    @Autowired(required = false)
    public void setIcebergMigrationSources(IcebergMigrationSources icebergMigrationSources) {
        this.icebergMigrationSources = icebergMigrationSources;
    }

    /** The plan of an hdfs-copy run (ADR 0105, lot H3). Injected by setter (ModularityTest). */
    private HdfsCopySources hdfsCopySources;

    @Lazy
    @Autowired(required = false)
    public void setHdfsCopySources(HdfsCopySources hdfsCopySources) {
        this.hdfsCopySources = hdfsCopySources;
    }

    /** The model of a compare run (ADR 0105, lot H8). Injected by setter (ModularityTest). */
    private CompareSources compareSources;

    @Lazy
    @Autowired(required = false)
    public void setCompareSources(CompareSources compareSources) {
        this.compareSources = compareSources;
    }

    /** The model of a kafka-mirror run (ADR 0105, lot H10). Injected by setter (ModularityTest). */
    private KafkaMirrorSources kafkaMirrorSources;

    @Lazy
    @Autowired(required = false)
    public void setKafkaMirrorSources(KafkaMirrorSources kafkaMirrorSources) {
        this.kafkaMirrorSources = kafkaMirrorSources;
    }

    /** The last value of an incremental Sqoop import (ADR 0105, lot H7). Injected by setter. */
    private SqoopIncremental sqoopIncremental;

    @Lazy
    @Autowired(required = false)
    public void setSqoopIncremental(SqoopIncremental sqoopIncremental) {
        this.sqoopIncremental = sqoopIncremental;
    }

    /**
     * The local services of a device (ADR 0027). By FIELD, for the same reason as
     * {@link #runtimeImageResolver}: tests build the adapter with its 15 arguments.
     */
    @Setter
    @Autowired
    private DeviceLocalServices deviceLocalServices = DeviceLocalServices.defaults();

    /**
     * The per-run NetworkPolicy (ADR 0019). Injected by FIELD for the same reason as
     * {@link #runtimeImageResolver}: tests build the adapter with its 15 arguments.
     */
    @Setter
    @Autowired
    private RunNetworkPolicies runNetworkPolicies = RunNetworkPolicies.defaults();

    /**
     * The tenant's registry credential (lot L1, ADR 0083 §1): by field and lazy, like
     * {@link #lowCodeSecrets}. Absent: no private image can be pulled.
     */
    @Setter
    @Lazy
    @Autowired(required = false)
    private RegistryPullSecret registryPullSecret;

    /**
     * ADR 0097: the build of a tenant runtime image ({@code graal.runtime.build.*}). By field: the
     * tests build the adapter with its positional arguments.
     */
    @Setter
    @Value("${graal.runtime.build.pip-index-url:}")
    private String runtimeBuildPipIndexUrl;
    @Setter
    @Value("${graal.runtime.build.bases:python}")
    private String runtimeBuildBases = "python";
    @Setter
    @Value("${graal.runtime.build.platform:linux/amd64}")
    private String runtimeBuildPlatform = "linux/amd64";
    @Setter
    @Value("${graal.runtime.build.layer-size-limit:4Gi}")
    private String runtimeBuildLayerSizeLimit = "4Gi";
    @Setter
    @Value("${graal.runtime.build.insecure-registries:}")
    private String runtimeBuildInsecureRegistries;

    /** The project's connections (lot L1, ADR 0083 §2): the only ones to open egress for a non-low-code job. */
    @Setter
    @Lazy
    @Autowired(required = false)
    private graal.systems.system.port.DataConnectionManagerInputPort dataConnections;

    private static boolean allPodsActive(List<Pod> pods) {
        try {
            return pods.stream().allMatch(p -> {
                if (p != null &&
                        p.getStatus().getContainerStatuses().stream()
                                .map(s -> s.getStarted() && s.getReady())
                                .reduce((a, b) -> a && b).get()
                ) {
                    return true;
                }
                return false;
            });
        } catch (Exception e) {
            log.error("Can process pods for status", e);
            return false;
        }
    }

    protected static void enrichWithEnv(Tenant tenant, Job job) {
        if (job.getOptions().getEnv() == null) {
            job.getOptions().setEnv(new HashMap<>());
        }
//        Object anObject = tenant.getMetadata().any().get("datalake-blob-storage-type");
//        if ("s3".equals(anObject)) {
//            String accessKeyId = tenant.getMetadata().any().get("datalake-blob-storage-access-id").toString();
//            String accessKeySecret = tenant.getMetadata().any().get("datalake-blob-storage-access-secret").toString();
//            String region = tenant.getMetadata().any().get("datalake-blob-storage-region").toString();
//            String bucket = tenant.getMetadata().any().get("datalake-blob-storage-bucket").toString();
//            String endpoint = tenant.getMetadata().any().getOrDefault("datalake-blob-storage-endpoint-internal",
//                            tenant.getMetadata().any().getOrDefault("datalake-blob-storage-endpoint", "").toString())
//                    .toString();
////                                Boolean pathStyleAccess = Boolean.valueOf(tenant.getMetadata().any().getOrDefault("datalake-blob-storage-path-style-access", "false").toString()); // TODO
//
//            job.getOptions().getEnv().put("AWS_ACCESS_KEY_ID", accessKeyId);
//            job.getOptions().getEnv().put("AWS_SECRET_ACCESS_KEY", accessKeySecret);
//            job.getOptions().getEnv().put("AWS_BUCKET", bucket);
//            job.getOptions().getEnv().put("AWS_ENDPOINT", endpoint);
//            job.getOptions().getEnv().put("AWS_DEFAULT_REGION", region);
//        }
    }
    /** Keys of the run's Secret (R0.3): what the init containers used to read in clear in their spec. */
    static final String RUN_CREDENTIALS_IDENTITY_ID = "GRAAL_IDENTITY_ID";
    static final String RUN_CREDENTIALS_IDENTITY_SECRET = "GRAAL_IDENTITY_SECRET";
    /**
     * SEC-4 (2026-10-06): the credentials of the infrastructure's metrics storage, read by the {@code metrics}
     * sidecar ({@code metrics.yaml.ftl}) through {@code secretKeyRef}. They used to be written in clear in
     * its command line: visible in the pod spec, {@code kubectl get pod -o yaml} and {@code ps}.
     */
    static final String RUN_CREDENTIALS_METRICS_USERNAME = "GRAAL_METRICS_USERNAME";
    static final String RUN_CREDENTIALS_METRICS_PASSWORD = "GRAAL_METRICS_PASSWORD";
    static final String RUN_CREDENTIALS_S3_ACCESS_KEY = "AWS_ACCESS_KEY_ID";
    static final String RUN_CREDENTIALS_S3_SECRET_KEY = "AWS_SECRET_ACCESS_KEY";
    /** ADR 0101: the session token of the temporary credentials (read by {@code prepare-s3}, aws-cli). */
    static final String RUN_CREDENTIALS_S3_SESSION_TOKEN = "AWS_SESSION_TOKEN";
    /** The model: the entries of the run's Secret that carry TEMPORARY storage credentials (ADR 0101). */
    static final String RUN_SECRET_STORAGE = "runSecretStorage";
    /** The model: true when {@code prepare-s3} receives temporary credentials (session token, no list). */
    static final String RUN_STORAGE_SESSION = "runStorageSession";
    /** Database migration (database-migration job): the password of the target database, and that of the git repository. */
    static final String RUN_CREDENTIALS_DATABASE_PASSWORD = "GRAAL_DATABASE_PASSWORD";
    static final String RUN_CREDENTIALS_GIT_PASSWORD = "GRAAL_GIT_PASSWORD";
    /** Additional entries of the run's Secret set by a preRun (FreeMarker model, never rendered). */
    static final String RUN_SECRET_EXTRA = "runSecretExtra";
    /** Like {@link #RUN_SECRET_EXTRA}, but creates the run's Secret on their own (without identity or library). */
    static final String RUN_SECRET_ALWAYS = "runSecretAlways";
    /** ADR 0114, K4: the main container image of the test of a Kerberized connection (client of the action). */
    static final String CONNECTION_PROBE_IMAGE = "connectionProbeImage";

    /**
     * One Secret PER RUN ({@code <key>-run-credentials}) that carries the job's identity and, if the run has
     * an S3 library, the S3 credentials of the libraries. Before (observed on 2026-09-28): the
     * identity's client secret was written into the {@code args} of {@code pull-secrets-and-files}
     * and {@code low-code}, the S3 credentials as literal {@code env} of {@code prepare-s3}.
     *
     * <p><strong>Lifetime = that of the object that carries the pods.</strong> The Secret is created AFTER
     * the Job (or the Deployment, the TFJob…) with an {@code ownerReference} to it: the Kubernetes garbage
     * collector deletes it with its owner (Job TTL, kill, deletion), with no
     * verb other than {@code create}. The first version created it BEFORE, without an owner: it
     * survived everything (security review of 2026-09-28, two Secrets still there 3 h 30 after their run).
     * The kubelet retries the pod startup as long as the Secret does not exist yet (a few
     * seconds: transient {@code CreateContainerConfigError}).</p>
     */
    static void createRunCredentialsSecret(KubernetesClient kubernetesClient, Tenant tenant, Job job, JobRun jobRun, Identity identity, List<ResolvedLibrary> libraries, String namespace, String key, HasMetadata owner) {
        createRunCredentialsSecret(kubernetesClient, tenant, job, jobRun, identity, libraries, namespace, key, owner, Map.of());
    }

    /**
     * @param extra additional entries: the S3 credentials of a low-code run
     *              ({@link #lowCodeS3SecretData}), only if the identity is there — without it, no
     *              Secret name in the rendering, hence nobody to read them.
     */
    static void createRunCredentialsSecret(KubernetesClient kubernetesClient, Tenant tenant, Job job, JobRun jobRun, Identity identity, List<ResolvedLibrary> libraries, String namespace, String key, HasMetadata owner, Map<String, String> extra) {
        createRunCredentialsSecret(kubernetesClient, tenant, job, jobRun, identity, libraries, namespace, key, owner, extra, Map.of());
    }

    /**
     * @param always entries that create the Secret on their own: the metrics storage credentials
     *               ({@link #metricsCredentials}), which the {@code metrics} sidecar reads whatever the run.
     */
    static void createRunCredentialsSecret(KubernetesClient kubernetesClient, Tenant tenant, Job job, JobRun jobRun, Identity identity, List<ResolvedLibrary> libraries, String namespace, String key, HasMetadata owner, Map<String, String> extra, Map<String, String> always) {
        createRunCredentialsSecret(kubernetesClient, tenant, job, jobRun, identity, libraries, namespace, key, owner, extra, always, null);
    }

    /**
     * @param sts the TEMPORARY credentials of the run (ADR 0101): they replace the permanent keys of the libraries;
     *            {@code null} = previous behavior
     */
    static void createRunCredentialsSecret(KubernetesClient kubernetesClient, Tenant tenant, Job job, JobRun jobRun, Identity identity, List<ResolvedLibrary> libraries, String namespace, String key, HasMetadata owner, Map<String, String> extra, Map<String, String> always,
                                           graal.systems.core.storage.sts.TemporaryCredentials sts) {
        Map<String, String> data = runCredentials(tenant, identity, libraries, sts);
        if (!data.isEmpty() && extra != null) {
            data.putAll(extra);
        }
        if (always != null) {
            data.putAll(always);
        }
        if (data.isEmpty() || owner == null) {
            return;
        }
        io.fabric8.kubernetes.api.model.Secret secret = new SecretBuilder()
                .withNewMetadata()
                .withNamespace(namespace)
                .withName(runCredentialsSecretName(key))
                .addToLabels(KubernetesUtils.TENANT_ID, tenant.getId())
                .addToLabels(KubernetesUtils.PROJECT_ID, job.getProjectId())
                .addToLabels(KubernetesUtils.JOB_ID, job.getId())
                .addToLabels(KubernetesUtils.RUN_ID, jobRun.getId())
                .addNewOwnerReference()
                .withApiVersion(owner.getApiVersion())
                .withKind(owner.getKind())
                .withName(owner.getMetadata().getName())
                .withUid(owner.getMetadata().getUid())
                .endOwnerReference()
                .endMetadata()
                .withType("Opaque")
                .withStringData(data)
                .build();
        // `create` only: a unique name per run, and the Role does not grant `update` on secrets.
        kubernetesClient.secrets().inNamespace(namespace).resource(secret).create();
    }

    static String runCredentialsSecretName(String key) {
        return key + "-run-credentials";
    }

    /** The name of the run's Secret if it will have one, otherwise {@code null} (the templates then keep the old rendering). */
    static String runCredentialsSecret(Tenant tenant, Identity identity, List<ResolvedLibrary> libraries, String key) {
        return runCredentials(tenant, identity, libraries).isEmpty() ? null : runCredentialsSecretName(key);
    }

    /**
     * The metrics storage credentials of the run's infrastructure (or device), for the run's
     * Secret; empty if they are not both set. SEC-4 (2026-10-06).
     */
    static Map<String, String> metricsCredentials(WithTargetAndMetadata infrastructureOrDevice) {
        Map<String, String> data = new LinkedHashMap<>();
        if (infrastructureOrDevice == null || infrastructureOrDevice.getMetadata() == null) {
            return data;
        }
        Object username = infrastructureOrDevice.getMetadata().any().get("metric-storage-username");
        Object password = infrastructureOrDevice.getMetadata().any().get("metric-storage-password");
        if (username != null && password != null) {
            data.put(RUN_CREDENTIALS_METRICS_USERNAME, username.toString());
            data.put(RUN_CREDENTIALS_METRICS_PASSWORD, password.toString());
        }
        return data;
    }

    static Map<String, String> runCredentials(Tenant tenant, Identity identity, List<ResolvedLibrary> libraries) {
        return runCredentials(tenant, identity, libraries, null);
    }

    /**
     * Like {@link #runCredentials(Tenant, Identity, List)}; with {@code sts} (ADR 0101), the three S3 entries are
     * the run's TEMPORARY credentials (bounded to the library objects, read-only) and never again the tenant's
     * permanent keys.
     */
    static Map<String, String> runCredentials(Tenant tenant, Identity identity, List<ResolvedLibrary> libraries,
                                              graal.systems.core.storage.sts.TemporaryCredentials sts) {
        Map<String, String> data = new LinkedHashMap<>();
        if (identity != null && identity.getId() != null && identity.getSecret() != null) {
            data.put(RUN_CREDENTIALS_IDENTITY_ID, identity.getId());
            data.put(RUN_CREDENTIALS_IDENTITY_SECRET, identity.getSecret());
        }
        // The S3 keys only if `prepare-s3` will exist, that is, if there is a FileLibrary:
        // otherwise a per-run Secret would carry the tenant's storage credentials for nothing.
        boolean fileLibrary = libraries != null && libraries.stream().anyMatch(l -> l.getLibrary() instanceof FileLibrary);
        Map<String, Object> m = tenant.getMetadata() != null ? tenant.getMetadata().any() : Map.of();
        if (fileLibrary && sts != null && "s3".equals(String.valueOf(m.get("libraries-blob-storage-type")))) {
            data.put(RUN_CREDENTIALS_S3_ACCESS_KEY, sts.accessKeyId());
            data.put(RUN_CREDENTIALS_S3_SECRET_KEY, sts.secretAccessKey());
            data.put(RUN_CREDENTIALS_S3_SESSION_TOKEN, sts.sessionToken());
        } else if (fileLibrary && "s3".equals(String.valueOf(m.get("libraries-blob-storage-type")))
                && m.get("libraries-blob-storage-access-id") != null && m.get("libraries-blob-storage-access-secret") != null) {
            data.put(RUN_CREDENTIALS_S3_ACCESS_KEY, m.get("libraries-blob-storage-access-id").toString());
            data.put(RUN_CREDENTIALS_S3_SECRET_KEY, m.get("libraries-blob-storage-access-secret").toString());
        }
        return data;
    }

    /**
     * The S3 credentials of a low-code run ({@link LowCodeS3Credentials}), of a YARN bridge application, or of a
     * Hadoop / Sqoop run that names an {@code s3a://<bucket>} ({@link HadoopS3Access}); empty for any other job.
     */
    private Mono<Optional<LowCodeS3Credentials.Resolved>> lowCodeS3(Tenant tenant, Job job, JobRun jobRun) {
        if (this.lowCodeS3Credentials != null && job.getLabels() != null
                && StringUtils.isNotBlank(job.getLabels().get(graal.systems.system.YarnBridgeMetadata.LABEL_BUCKET))
                && StringUtils.isNotBlank(job.getLabels().get(graal.systems.system.YarnBridgeMetadata.LABEL_BRIDGE))) {
            // YARN bridge (ADR 0054): the run reads the application's staging and data, and writes its output,
            // in the bridge's bucket — same rules as low-code (job identity, project label). The bridge's job is
            // recognized by its LABELS: `bridgeId` is not a column of `job`, it is null for a job re-read from the database
            // (on dev on 2026-10-23, the ApplicationMaster had no key: "No AWS Credentials provided").
            return this.lowCodeS3Credentials.resolveNamed(tenant, job,
                    job.getLabels().get(graal.systems.system.YarnBridgeMetadata.LABEL_BUCKET), true);
        }
        if (this.lowCodeS3Credentials != null && HadoopS3Access.applies(job.getOptions())) {
            // apachehadoop, apachemapreduce, apachesqoop: the bucket named in s3a:// by the job or its run, under
            // the rules of low-code (job identity, project label), read-write; its S3A properties
            // validated HERE, before any Kubernetes object (400 rather than a half-created run).
            Set<String> buckets;
            try {
                buckets = HadoopS3Access.buckets(job, jobRun);
            } catch (RuntimeException refused) {
                return Mono.error(refused);
            }
            if (buckets.isEmpty()) {
                return Mono.just(Optional.empty());
            }
            if (buckets.size() > 1) {
                return Mono.error(StandardErrorCodes.LOWCODE_S3_BUCKET.wrapAsException(
                        "A Hadoop or Sqoop run reads and writes a single S3 bucket in this version, this one names " + buckets));
            }
            return this.lowCodeS3Credentials.resolveNamed(tenant, job, buckets.iterator().next(), true)
                    .doOnNext(s3 -> s3.ifPresent(HadoopS3Access::properties));
        }
        if (this.lowCodeS3Credentials != null && job.getOptions() instanceof SASOptions sas) {
            // sas: the bucket of `output` and of the S3 LIBNAMEs without keys (SasRunModel#bucket), same rules, before any object.
            try {
                Optional<String> bucket = SasRunModel.bucket(sas);
                return bucket.isEmpty() ? Mono.just(Optional.empty())
                        : this.lowCodeS3Credentials.resolveNamed(tenant, job, bucket.get(), true);
            } catch (RuntimeException refused) {
                return Mono.error(refused);
            }
        }
        if (!(job.getOptions() instanceof LowCodeOptions) || this.lowCodeS3Credentials == null) {
            return Mono.just(Optional.empty());
        }
        return this.lowCodeS3Credentials.resolve(tenant, job);
    }

    /** The connection of a Sqoop job ({@link SqoopConnections}), empty for any other job. */
    private Mono<Optional<SqoopConnections.Resolved>> sqoopConnection(Tenant tenant, Job job, JobRun jobRun) {
        if (this.sqoopConnections == null || !(job.getOptions() instanceof SqoopOptions)) {
            return Mono.just(Optional.empty());
        }
        return this.sqoopConnections.resolve(tenant, job, jobRun);
    }

    /**
     * The connections BOUND to the job ({@link ConnectionBindings}, ADR 0109), resolved BEFORE everything else: a
     * refusal (identity without permission, connection of another project, device) leaves nothing behind and does
     * not depend on the target. Without a resolver (adapter built by hand): a job that binds connections is
     * refused, never launched without them.
     */
    private Mono<ConnectionBindings.Resolved> connectionBindings(Tenant tenant, Job job, JobRun jobRun) {
        // ADR 0120 §4: the managed data store connections cited by a low-code DAG are BOUND implicitly, after the
        // explicit bindings (LOWCODE_CONN_* prefixes, reserved: no explicit binding takes them).
        Mono<ConnectionBindings.Resolved> implicit = job.getOptions() instanceof LowCodeOptions && this.connectionBindings != null
                ? this.connectionBindings.resolveLowCode(tenant, job, jobRun)
                : Mono.just(ConnectionBindings.Resolved.NONE);
        return explicitConnectionBindings(tenant, job, jobRun).zipWith(implicit, ConnectionBindings.Resolved::and);
    }

    private Mono<ConnectionBindings.Resolved> explicitConnectionBindings(Tenant tenant, Job job, JobRun jobRun) {
        boolean bound = job.getOptions() != null && job.getOptions().getConnectionBindings() != null
                && !job.getOptions().getConnectionBindings().isEmpty();
        if (!bound) {
            return Mono.just(ConnectionBindings.Resolved.NONE);
        }
        if (this.connectionBindings == null) {
            return Mono.error(() -> ConnectionBindings.refused("connection_bindings: the connection binding resolver is not available"));
        }
        if (job.isContinuous() || job.getOptions() instanceof RuntimeOptions) {
            return Mono.error(() -> ConnectionBindings.refused("connection_bindings: a continuous job or a runtime build does not receive bound connections"
                    + " in this version (ordinary jobs only)"));
        }
        return this.connectionBindings.resolve(tenant, job, jobRun);
    }

    /** The job's Kerberized connection ({@link KerberosConnections}), empty otherwise; the test of a connection: lot K4. */
    private Mono<Optional<KerberosConnections.Resolved>> kerberosConnection(Tenant tenant, Job job, JobRun jobRun,
                                                                           Optional<graal.systems.system.ConnectionTestRuns.Launch> connectionTest) {
        if (this.kerberosConnections == null) {
            return Mono.just(Optional.empty());
        }
        // ADR 0114, lot K3: the run's target first (trusted or not, identity's infrastructure) — a keytab that LEAVES
        // graal is refused towards an untrusted cluster BEFORE any secret read; a Secret of the customer's cluster
        // goes through.
        if (job.getOptions() == null || job.getOptions().getConnections() == null || job.getOptions().getConnections().isEmpty()) {
            return Mono.just(Optional.empty());
        }
        return getTarget(tenant, jobRun.getInfrastructureId(), jobRun.getDeviceId())
                .map(target -> Optional.<WithTargetAndMetadata>of(target))
                .defaultIfEmpty(Optional.empty())
                .flatMap(target -> this.kerberosConnections.resolve(tenant, job, jobRun, connectionTest, target.orElse(null)));
    }

    /**
     * The template model of a PLATFORM job (ADR 0105): the configuration of a Hadoop assessment
     * ({@link HadoopAssessSources}, H6) or the plan of an HDFS copy ({@link HdfsCopySources}, H3); empty otherwise.
     */
    private Mono<Map<String, Object>> platformJobModel(Tenant tenant, Job job) {
        if (job.getOptions() instanceof graal.systems.system.HadoopAssessOptions) {
            if (this.hadoopAssessSources == null) {
                return Mono.error(new graal.systems.core.FeatureDisabledException("job-type/hadoop-assess"));
            }
            return this.hadoopAssessSources.config(tenant, job)
                    .map(c -> c.<Map<String, Object>>map(json -> Map.of(HadoopAssessSources.MODEL, json)).orElse(Map.of()));
        }
        if (job.getOptions() instanceof graal.systems.system.IcebergMigrationOptions) {
            if (this.icebergMigrationSources == null) {
                return Mono.error(new graal.systems.core.FeatureDisabledException("job-type/iceberg-migration"));
            }
            return this.icebergMigrationSources.model(tenant, job)
                    .map(m -> m.<Map<String, Object>>map(model -> Map.of(IcebergMigrationSources.MODEL, model)).orElse(Map.of()));
        }
        if (job.getOptions() instanceof graal.systems.system.HdfsCopyOptions) {
            if (this.hdfsCopySources == null) {
                return Mono.error(new graal.systems.core.FeatureDisabledException("job-type/hdfs-copy"));
            }
            return this.hdfsCopySources.model(tenant, job).map(m -> m.<Map<String, Object>>map(model -> Map.of(
                    HdfsCopySources.MODEL, model, HdfsCopySources.CONF_MODEL, model.get("conf"))).orElse(Map.of()));
        }
        if (job.getOptions() instanceof graal.systems.system.CompareOptions) {
            if (this.compareSources == null) {
                return Mono.error(new graal.systems.core.FeatureDisabledException("job-type/compare"));
            }
            return this.compareSources.model(tenant, job)
                    .map(m -> m.<Map<String, Object>>map(model -> Map.of(CompareSources.MODEL, model)).orElse(Map.of()));
        }
        if (job.getOptions() instanceof graal.systems.system.KafkaMirrorOptions) {
            if (this.kafkaMirrorSources == null) {
                return Mono.error(new graal.systems.core.FeatureDisabledException("job-type/kafka-mirror"));
            }
            return this.kafkaMirrorSources.model(tenant, job)
                    .map(m -> m.<Map<String, Object>>map(model -> Map.of(KafkaMirrorSources.MODEL, model)).orElse(Map.of()));
        }
        if (job.getOptions() instanceof graal.systems.system.SqoopOptions && this.sqoopIncremental != null) {
            return this.sqoopIncremental.lastValue(tenant, job)
                    .map(v -> v.<Map<String, Object>>map(value -> Map.of(SqoopIncremental.MODEL, value)).orElse(Map.of()));
        }
        return Mono.just(Map.of());
    }

    /**
     * The Spark configuration of the cited Hive metastore and Kerberized HDFS ({@link HiveMetastoreConnections}), empty
     * otherwise.
     */
    private Mono<Map<String, String>> hiveMetastoreConf(Tenant tenant, Job job) {
        if (this.hiveMetastoreConnections == null) {
            return Mono.just(Map.of());
        }
        return this.hiveMetastoreConnections.sparkConf(tenant, job);
    }

    /** The secrets referenced by the low-code DAG ({@link LowCodeSecrets}), empty for any other job. */
    private Mono<LowCodeSecrets.Resolved> lowCodeSecrets(Tenant tenant, Job job, JobRun jobRun) {
        if (!(job.getOptions() instanceof LowCodeOptions) || this.lowCodeSecrets == null) {
            return Mono.just(LowCodeSecrets.Resolved.NONE);
        }
        return this.lowCodeSecrets.resolve(tenant, job, jobRun);
    }

    /**
     * The destinations of the connections the job cites ({@code options.connections}); 501 without Cilium for an {@code http}
     * one.
     */
    private Mono<RunConnections.Destinations> runConnections(Tenant tenant, Job job) {
        // ADR 0109: a BOUND connection opens network egress like a cited connection.
        List<String> ids = graal.systems.system.ConnectionBindingRules.connectionIds(job.getOptions());
        if (ids == null || ids.isEmpty()) {
            return Mono.just(RunConnections.Destinations.NONE);
        }
        if (this.dataConnections == null) {
            return Mono.error(() -> StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException("No data connection service: the connections of the job cannot be opened"));
        }
        return this.dataConnections.internalFindConnections(tenant, job.getProjectId()).collectList().map(all -> {
            List<graal.systems.system.DataConnection> selected = RunConnections.select(ids, all, job.getProjectId());
            RunConnections.requireFqdnSupport(selected, this.runNetworkPolicies.isCilium());
            return RunConnections.of(selected);
        });
    }

    /** The registry credential this run needs ({@link RegistryPullSecret}), empty for a public image. */
    private Mono<Optional<RegistryPullSecret.Auth>> registryAuth(Tenant tenant, Job job) {
        if (this.registryPullSecret == null) {
            return Mono.just(Optional.empty());
        }
        return this.registryPullSecret.resolve(tenant, job, runtimeImageOf(job));
    }

    /**
     * The image from the runtimes TABLE for this job, {@code null} if it names its own ({@code docker_image},
     * docker job): only the former may receive the platform's credential ({@link RegistryPullSecret}).
     * An impossible resolution returns {@code null} here: the template rendering will refuse it with its code.
     */
    private String runtimeImageOf(Job job) {
        if (job.getOptions() == null || StringUtils.isNotBlank(job.getOptions().getDockerImage())
                || job.getOptions() instanceof DockerOptions) {
            return null;
        }
        try {
            return this.runtimeImageResolver.resolve(job);
        } catch (RuntimeException unresolved) {
            return null;
        }
    }

    /** The entries of the run's Secret for these credentials: two keys, never the endpoint (not a secret). */
    static Map<String, String> lowCodeS3SecretData(Optional<LowCodeS3Credentials.Resolved> s3) {
        Map<String, String> data = new LinkedHashMap<>();
        s3.ifPresent(r -> {
            data.put(LowCodeS3Credentials.SECRET_ACCESS_KEY, r.accessKey());
            data.put(LowCodeS3Credentials.SECRET_SECRET_KEY, r.secretKey());
        });
        return data;
    }

    private static EnvVar envFromSecret(String name, String secret, String key) {
        return new EnvVarBuilder().withName(name)
                .withNewValueFrom().withNewSecretKeyRef().withName(secret).withKey(key).endSecretKeyRef().endValueFrom()
                .build();
    }

    private static List<Container> getInitContainers(Tenant tenant, List<ResolvedLibrary> libraries, String toolboxImage) {
        return getInitContainers(tenant, libraries, toolboxImage, null);
    }

    static List<Container> getInitContainers(Tenant tenant, List<ResolvedLibrary> libraries, String toolboxImage, String credentialsSecret) {
        return getInitContainers(tenant, libraries, toolboxImage, credentialsSecret, false);
    }

    /**
     * @param session true when the run's Secret carries TEMPORARY credentials (ADR 0101): {@code prepare-s3} also
     * reads
     *                {@code AWS_SESSION_TOKEN}, and no longer lists the whole bucket (the session policy only
     *                grants the named objects — a list would be refused, and it was a leak of the names of
     *                other projects' libraries into the run log)
     */
    static List<Container> getInitContainers(Tenant tenant, List<ResolvedLibrary> libraries, String toolboxImage, String credentialsSecret, boolean session) {
        Map<? extends Class<? extends Library>, List<ResolvedLibrary>> collect = libraries.stream()
                .collect(Collectors.groupingBy(l -> l.getLibrary().getClass()));

        List<Container> containers = collect.entrySet().stream()
                .filter(e -> e.getKey().equals(FileLibrary.class)) // TODO filter
                .map(e -> {
                    if (e.getKey().equals(FileLibrary.class)) {
                        // A tenant without library storage cannot provide the file: an
                        // explicit error, like POST /libraries, rather than an NPE as an anonymous 500.
                        Object storageType = tenant.getMetadata() == null ? null : tenant.getMetadata().any().get("libraries-blob-storage-type");
                        if (storageType == null) {
                            throw StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
                        }
                        String objectStorageType = storageType.toString();
                        if ("s3".equals(objectStorageType)) {
                            // 2026-10-03: explicit 400 instead of a 500 (NPE) for a tenant without storage.
                            String accessKeyId = graal.systems.core.TenantStorage.require(tenant.getMetadata(), "libraries-blob-storage-access-id");
                            String accessKeySecret = graal.systems.core.TenantStorage.require(tenant.getMetadata(), "libraries-blob-storage-access-secret");
                            String region = graal.systems.core.TenantStorage.require(tenant.getMetadata(), "libraries-blob-storage-region");
                            String bucket = graal.systems.core.TenantStorage.require(tenant.getMetadata(), "libraries-blob-storage-bucket");
                            String endpoint = java.util.Objects.requireNonNullElse(graal.systems.core.TenantStorage.endpoint(tenant.getMetadata(), "libraries"), "");
//                                Boolean pathStyleAccess = Boolean.valueOf(tenant.getMetadata().any().getOrDefault("libraries-blob-storage-path-style-access", "false").toString()); // TODO

                            // No more `--debug` on `aws`: it logged every signed request (access
                            // key, headers) in the pod logs (2026-09-28). ⚠️ The credentials
                            // remain as LITERAL `env` in the pod spec — to be moved to a run
                            // Secret (debt 28, platform part).
                            List<ResolvedLibrary> bm = e.getValue();
                            List<EnvVar> env = new ArrayList<>(List.of(
                                    // R0.3: through the run's Secret when it exists; in clear
                                    // only for the flows that do not go through run().
                                    credentialsSecret != null
                                            ? envFromSecret("AWS_ACCESS_KEY_ID", credentialsSecret, RUN_CREDENTIALS_S3_ACCESS_KEY)
                                            : new EnvVarBuilder().withName("AWS_ACCESS_KEY_ID").withValue(accessKeyId).build(),
                                    credentialsSecret != null
                                            ? envFromSecret("AWS_SECRET_ACCESS_KEY", credentialsSecret, RUN_CREDENTIALS_S3_SECRET_KEY)
                                            : new EnvVarBuilder().withName("AWS_SECRET_ACCESS_KEY").withValue(accessKeySecret).build(),
                                    new EnvVarBuilder()
                                            .withName("AWS_DEFAULT_REGION")
                                            .withValue(region)
                                            .build()));
                            boolean temporary = session && credentialsSecret != null;
                            if (temporary) {
                                // ADR 0101: temporary credentials — aws-cli reads the session token.
                                env.add(envFromSecret("AWS_SESSION_TOKEN", credentialsSecret, RUN_CREDENTIALS_S3_SESSION_TOKEN));
                            }
                            return new ContainerBuilder()
                                    .withName("prepare-s3")
                                    .withSecurityContext(restrictedContainerSecurityContext())
                                    .withEnv(env)
                                    .withImage(toolboxImage)
                                    .withVolumeMounts(new VolumeMountBuilder()
                                            .withMountPath("/workspace")
                                            .withName("workspace-volume")
                                            .build())
                                    .withCommand("/bin/sh", "-c")
                                    .withArgs(
                                            Stream.of(
//                                                            "sh",
//                                                            "-c",
                                                            (temporary ? "" : "aws s3 ls s3://" + bucket + " --endpoint-url " + endpoint + " --no-verify-ssl --output json;\n") +
                                                                    bm.stream()
                                                                            .map(i -> "aws s3 cp s3://" + bucket + "/" + ((FileLibrary) i.getLibrary()).getKey() + " \"/workspace/" + i.getName() + "\" --endpoint-url " + endpoint + " --no-verify-ssl --no-progress;")
                                                                            .collect(Collectors.joining("\n")) +
                                                                    "\n" +
                                                                    "ls /workspace/\n"
                                                    )
                                                    .collect(Collectors.toList())
                                    )
                                    .build();
                        } else {
                            throw StandardErrorCodes.LIBRARY_NOT_FOUND.wrapAsException("'" + objectStorageType + "'");
                        }
                    }
//                    else if (e.getKey().equals(MavenLibrary.class)) {
//                        // TODO
//
//                    } else if (e.getKey().equals(PyPiLibrary.class)) {
//                        // TODO
//
//                    } else if (e.getKey().equals(CranLibrary.class)) {
//                        // TODO
//
//                    }
//                    else if (e.getKey().equals(VirtualLibrary.class)) {
//
//                    }
                    throw StandardErrorCodes.LIBRARY_NOT_FOUND.wrapAsException(e.getKey().getSimpleName());
                })
                .collect(Collectors.toList());
        return containers;
    }

    /**
     * SEC-5 (2026-10-06): no debug command is written into the job metadata anymore (the
     * {@code debugCommands} key was copied as is into the script, and the metadata comes from
     * the caller). The debug blocks are FIXED, in {@code debug.sh.ftl}, chosen by the
     * {@code debug} key. Only the Spark setting for {@code azure} remains here.
     */
    protected static void enrichMetadataWithDebug(Job job) {
        if (isDebugEnabledFor(job, "azure")) {
            if (job.getOptions() instanceof SparkOptions options) {
                if (options.getConf() == null) {
                    options.setConf(new HashMap<>());
                }
                options.getConf().put("spark.kubernetes.driverEnv.AZURE_LOG_LEVEL", "verbose");
                options.getConf().put("spark.executorEnv.AZURE_LOG_LEVEL", "verbose");
            }
        }
    }

//    protected static void prepareCoreSite(Tenant tenant, Map<String, Object> root) {
//        String endpoint = tenant.getMetadata().any().getOrDefault("datalake-blob-storage-endpoint-internal",
//                tenant.getMetadata().any().get("datalake-blob-storage-endpoint")).toString();
//        root.put("blob", Map.of(
//                        "endpoint", endpoint
//                )
//        );
//    }
//
//    protected static void prepareYarnSite(Tenant tenant, Map<String, Object> root) {
//        String endpoint = tenant.getMetadata().any().getOrDefault("api-endpoint-internal",
//                tenant.getMetadata().any().get("api-endpoint")).toString();
//        URI uri = URI.create(endpoint);
//        root.put("yarn", Map.of(
//                        "hostname", uri.getHost(),
//                        "port", Map.of(
//                                "ipc", "8081",
//                                "http", String.valueOf(uri.getPort()) // TODO port ipc
//                        )
//                )
//        );
//    }
//
//    protected static void prepareMapredSite(Tenant tenant, Map<String, Object> root) {
//        String endpoint = tenant.getMetadata().any().getOrDefault("api-endpoint-internal",
//                tenant.getMetadata().any().get("api-endpoint")).toString();
//        URI uri = URI.create(endpoint);
//        root.put("yarn", Map.of(
//                        "hostname", uri.getHost(),
//                        "port", Map.of(
//                                "ipc", "8081",
//                                "http", String.valueOf(uri.getPort()) // TODO port ipc
//                        )
//                )
//        );
//    }

    protected static boolean isDebugEnabledFor(Job job, String entry) {
        return job.getMetadata() != null
                && Arrays.stream(((String) job.getMetadata().any().getOrDefault("debug", "")).split(","))
                .anyMatch(s -> s.equalsIgnoreCase(entry) || s.equalsIgnoreCase("all"));
    }

    protected static Tuple2<Instant, String> parseLog(String line) {
        int i = line.indexOf(" ");
        return Tuples.of(Instant.parse(line.substring(0, i)), line.substring(i + 1));
    }

    /**
     * Runtime image build: switched off, 501 {@code feature_disabled} (debt 53, 2026-10-03).
     * It rendered {@code job.yaml.ftl} as type {@code runtime} (init {@code ubuntu:xenial} + kaniko,
     * images outside Harbor) after creating a 20 Gi PVC, without ever creating the Job. The
     * {@code runtime} branch of the templates is removed; the domain ({@code RuntimeManager}) no longer calls here.
     */
    @Override
    public Mono<JobRun> buildRuntime(Tenant tenant, Runtime runtime, Job job, JobRun jobRun) {
        return Mono.error(() -> new FeatureDisabledException(RuntimeOptions.BUILD_FEATURE));
    }

    @Override
    public Mono<Void> deleteRuntime(Tenant tenant, Runtime r) {
//        KubernetesTarget target = (KubernetesTarget) tenant.getTarget();
//        return this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
//            String namespace = target.getNamespace();
//
//            Map<String, Object> root = new HashMap<>();
//            root.put("tenant", tenant);
//            root.put("target", target);
//            root.put("kubeConfig", kubernetesClient.getConfiguration());
//
//            // TODO
////            // job
////            io.fabric8.kubernetes.api.model.batch.Job jobV1 = kubernetesClient.batch().jobs().inNamespace(namespace)
////                    .load(this.freemarkerRenderer.render("runtime.yaml.ftl", root))
////                    .item();
////            kubernetesClient.batch().jobs().create(jobV1);
//
//            return null;
//        }).subscribeOn(Schedulers.boundedElastic())
//                .then(Mono.empty());
        return Mono.empty();
    }

    @Override
    public Mono<Job> prepareJob(Tenant tenant, Job job) {
        // No more Kubernetes CronJob (R2.3, ADR 0018): a scheduled job is scheduled by the INTERNAL
        // planner (`scheduler.planning.JobPlanner`), which creates normal runs. The CronJob created here
        // rendered `batch/v1beta1`, removed from the API since Kubernetes 1.25, and targeted a
        // service account `<job>-sa` that nothing creates anymore.
        return Mono.just(job);
    }

    /**
     * The job identity is OPTIONAL for a run.
     *
     * <p>Before: {@code Mono.zip(findIdentityById(job.identityId), …)} — for a job without
     * {@code identity_id}, the IAM adapter returns an empty {@code Mono}, so does the {@code zip}, and the run
     * ended <strong>without creating a Job and without an error</strong>: a row in the database at
     * {@code unknown}, and nothing in the cluster. A {@code print("ok")} job has nothing to ask the API;
     * the identity (Keycloak client of the tenant realm) only serves the init containers that call it
     * back (files, secrets, Hive token), rendered only if it exists.</p>
     *
     * <p>An {@code identity_id} that is set but cannot be found is an outright error.</p>
     */
    private Mono<Optional<Identity>> findOptionalIdentity(Tenant tenant, Job job) {
        if (StringUtils.isBlank(job.getIdentityId())) {
            return Mono.just(Optional.empty());
        }
        return this.identityRepositoryAdapter.findIdentityById(tenant, job.getIdentityId())
                .map(Optional::of)
                .switchIfEmpty(Mono.error(() -> new IllegalStateException(
                        "Identity " + job.getIdentityId() + " not found for job " + job.getId())));
    }

    private Mono<? extends WithTargetAndMetadata> getTarget(Tenant tenant, String infrastructureId, String deviceId) {
        if (StringUtils.isNotBlank(infrastructureId)) {
            return this.infrastructureManagerInputPort.findInfrastructureById(tenant, infrastructureId);
        } else if (StringUtils.isNotBlank(deviceId)) {
            return this.deviceManagerInputPort.findDeviceById(tenant, deviceId);
        } else {
            // Same rule as in JobManager: a missing parameter is NAMED (400), it is not
            // to be guessed from the server log.
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"));
        }
    }

    @Override
    public Mono<Services> findServicesByInfrastructure(Infrastructure infrastructure) {
        KubernetesTarget target = (KubernetesTarget) infrastructure.getTarget();
        return this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {

                    Services services = new Services();
                    // argo
                    List<Pod> workflowPods = kubernetesClient.pods().inNamespace("addons-dev-workflow").list().getItems();
                    services.setWorkflow(workflowPods.size() > 0 && allPodsActive(workflowPods));
                    // cronworkflows  argoproj.io/v1alpha1
                    // workflows  argoproj.io/v1alpha1

                    // logging
                    List<Pod> loggingPods = kubernetesClient.pods().inNamespace("addons-dev-log").list().getItems();
                    services.setLogging(loggingPods.size() > 0 && allPodsActive(loggingPods));

                    // nvidia
                    List<Pod> nvidiaPods = kubernetesClient.pods().inNamespace("addons-dev-nvidia").list().getItems();
                    services.setNvidia(nvidiaPods.size() > 0 && allPodsActive(nvidiaPods));

                    // yunikorn
//                List<Pod> pods = kubernetesClient.pods().inNamespace("addons-dev-log").list().getItems();
//                services.setLogging(allPodsActive(pods));

                    // ADR 0048: TensorFlow, PyTorch, XGBoost and MXNet run without a Kubeflow operator
                    // (indexed Job + headless Service, created by graal): available everywhere. MPI has no
                    // path.
                    Services.Runtimes runtimes = new Services.Runtimes();
                    runtimes.setMpi(false);
                    runtimes.setMxnet(true);
                    runtimes.setXgboost(true);
                    runtimes.setTensorflow(true);
                    runtimes.setPytorch(true);
                    runtimes.setSpark(true);
                    services.setRuntimes(runtimes);
                    // kubeflow.org MXJob

                    return services;
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    /** The {@code graal.trace.k8s.run.submit} span; optional (tests built by hand: no span). */
    @Setter
    @Autowired(required = false)
    private io.micrometer.observation.ObservationRegistry observationRegistry = io.micrometer.observation.ObservationRegistry.NOOP;

    /**
     * The submission of a run to Kubernetes, observed: job type as a low-cardinality attribute, run and
     * tenant as span attributes. The pod's {@code TRACEPARENT} (RunTelemetry) is that of THIS span.
     */
    @Override
    public Mono<JobRun> run(Tenant tenant, Job job, JobRun jobRun, List<FirewallRule> firewallRules) {
        return graal.systems.core.metrics.GraalObservations.observe(this.observationRegistry,
                graal.systems.core.metrics.GraalObservations.K8S_RUN_SUBMIT, "k8s run submit",
                io.micrometer.common.KeyValues.of(graal.systems.core.metrics.GraalObservations.kv("graal.run.type",
                        job.getOptions() == null ? null : typeName(job.getOptions()))),
                io.micrometer.common.KeyValues.of(
                        graal.systems.core.metrics.GraalObservations.kv(graal.systems.core.metrics.GraalObservations.RUN_ID, jobRun.getId()),
                        graal.systems.core.metrics.GraalObservations.kv(graal.systems.core.metrics.GraalObservations.TENANT_ID, tenant == null ? null : tenant.getId())),
                null, null, () -> submit(tenant, job, jobRun, firewallRules));
    }

    private static String typeName(Options options) {
        try {
            return graal.systems.system.json.JsonTypeNames.of(options);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** The test of a connection (ADR 0071, addendum of 2026-11-04) arrives through the Reactor context, never through the job. */
    private Mono<JobRun> submit(Tenant tenant, Job job, JobRun jobRun, List<FirewallRule> firewallRules) {
        return Mono.deferContextual(ctx -> submit(tenant, job, jobRun, firewallRules,
                ctx.<graal.systems.system.ConnectionTestRuns.Launch>getOrEmpty(graal.systems.system.ConnectionTestRuns.Launch.class)));
    }

    @SneakyThrows
    private Mono<JobRun> submit(Tenant tenant, Job job, JobRun jobRun, List<FirewallRule> firewallRules,
                                Optional<graal.systems.system.ConnectionTestRuns.Launch> connectionTest) {
        if (connectionTest.isPresent() && !(graal.systems.system.ConnectionTestRuns.isTestJob(job) && job.getOptions() instanceof PythonOptions)) {
            // Second barrier: JobManager has already replaced the test's job with its canonical form.
            return Mono.error(StandardErrorCodes.JOB_INVALID.wrapAsException(graal.systems.system.ConnectionTestRuns.NOT_A_PUBLIC_JOB));
        }
        if (job.getOptions() instanceof HadoopOptions) {
            // Raw hadoop type switched off (2026-11-03): before any credential — the staging STS call went out,
            // then Kyverno refused the fetch-job-xml init (amazon/aws-cli, outside Harbor).
            return Mono.error(new FeatureDisabledException(HadoopOptions.FEATURE));
        }
        if (job.getOptions() instanceof LowCodeOptions) {
            // Before any handover of a key or secret (LowCodeS3Credentials, LowCodeSecrets, which read
            // the job's identity): the latter must be the one frozen at run launch.
            try {
                LowCodeCredentials.checkFrozenIdentity(job, jobRun);
            } catch (RuntimeException refused) {
                return Mono.error(refused);
            }
        }
        return connectionBindings(tenant, job, jobRun).flatMap(bindings -> Mono.zip(
                        findOptionalIdentity(tenant, job),
                        getTarget(tenant, jobRun.getInfrastructureId(), jobRun.getDeviceId()),
                        this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(e -> e.getId()),
                        resolveLibraries(tenant, job),
                        lowCodeS3(tenant, job, jobRun),
                        lowCodeSecrets(tenant, job, jobRun),
                        runConnections(tenant, job),
                        // Mono.zip stops at eight sources: the registry auth (lot L1), the Sqoop connection
                        // (turnkey), the Kerberized connection (ADR 0105, H1), the Hive metastore (ADR 0106, H2d) and
                        // the platform job model (H6 assessment, H3 HDFS copy) share the eighth.
                        Mono.zip(registryAuth(tenant, job), sqoopConnection(tenant, job, jobRun), kerberosConnection(tenant, job, jobRun, connectionTest),
                                hiveMetastoreConf(tenant, job), platformJobModel(tenant, job))
                )
                // Everything that follows talks to the target's apiserver (fabric8, BLOCKING). Without this
                // publishOn, the zip handed back on the R2DBC thread (reactor-tcp-nio-*) and the
                // final subscribeOn changed nothing: measured on 2026-09-30 in the log of a
                // run on a device ("[ctor-tcp-nio-17] DeviceLocalServices").
                .publishOn(Schedulers.boundedElastic())
                .flatMap(t4 -> {
                    WithTargetAndMetadata withTargetAndMetadata = t4.getT2();
                    Identity identity = t4.getT1().orElse(null);
                    Map<String, InstanceType> instanceTypes = t4.getT3();
                    KubernetesTarget target = (KubernetesTarget) withTargetAndMetadata.getTarget();
                    List<ResolvedLibrary> resolvedLibraries = t4.getT4();
                    // fix/lowcode-definition: the S3 keys of the low-code DAG, for the run's Secret.
                    // ADR 0025 "external cluster" / ADR 0027: the tenant's RGW keys (libraries,
                    // low-code S3) NEVER go to a device's cluster, even a trusted one.
                    // JobManager already refuses these runs; this is the second barrier.
                    boolean onDevice = withTargetAndMetadata instanceof Device;
                    // Review of 2026-10-24 (ADR 0025): a cluster controlled by the tenant — device, or infrastructure
                    // whose target was written by a tenant administrator (`trusted` false).
                    boolean untrustedCluster = graal.systems.system.UntrustedClusters.isUntrusted(withTargetAndMetadata);
                    Infrastructure untrustedInfrastructure = withTargetAndMetadata instanceof Infrastructure infrastructure
                            && !infrastructure.isTrusted() ? infrastructure : null;
                    if (untrustedInfrastructure != null && t4.getT8().getT3().filter(k -> !k.inCluster()).isPresent()) {
                        // The keytab of a Kerberized connection never goes to a tenant cluster (ADR 0025);
                        // second barrier (KerberosConnections refuses before any read). ADR 0114, lot K3 (amends
                        // ADR 0088 §4): a key that STAYS in the customer's cluster (cluster-secret) goes through.
                        return Mono.error(graal.systems.system.UntrustedClusters.refusal(untrustedInfrastructure,
                                List.of("the Kerberos keytab of a data connection")).orElseThrow());
                    }
                    if (untrustedCluster && bindings.hasSecretMaterial()) {
                        // ADR 0109: the credentials of a BOUND connection (password, token, keys, DSN, pinned
                        // certificate) never go to a tenant cluster — explicit refusal, before any object.
                        return Mono.error(untrustedInfrastructure != null
                                ? graal.systems.system.UntrustedClusters.refusal(untrustedInfrastructure,
                                List.of("the credentials of the bound data connections (connection_bindings)")).orElseThrow()
                                : StandardErrorCodes.INFRASTRUCTURE_NOT_TRUSTED.wrapAsException(withTargetAndMetadata.getId(),
                                "the credentials of the bound data connections (connection_bindings)"));
                    }
                    // ADR 0101: STS armed AND `allow-untrusted` — an untrusted infrastructure receives the libraries
                    // and hadoop staging through bounded TEMPORARY credentials, never again the tenant's keys.
                    // Never a device (ADR 0027, unchanged).
                    boolean scopedUntrusted = untrustedInfrastructure != null && this.runStorageCredentials.allowsUntrusted();
                    if (untrustedInfrastructure != null) {
                        // EXPLICIT refusal, before any Kubernetes object, of what the launch actually resolved (the
                        // domain has already refused what the job declares) — never a silent omission.
                        Optional<graal.systems.core.InternalException> refused = graal.systems.system.UntrustedClusters.refusal(
                                untrustedInfrastructure, withheldOnUntrustedInfrastructure(tenant, job, jobRun, identity, t4.getT4(),
                                        t4.getT5().isPresent(), !t4.getT6().env().isEmpty(), t4.getT8().getT1().isPresent(),
                                        t4.getT8().getT2().isPresent(), scopedUntrusted));
                        if (refused.isPresent()) {
                            return Mono.error(refused.get());
                        }
                    }
                    Map<String, String> lowCodeS3Secret = untrustedCluster ? Map.of() : lowCodeS3SecretData(t4.getT5());
                    // Debt 34: LowCodeSecrets already refuses a run on a device; second barrier here.
                    Map<String, String> lowCodeSecretData = new LinkedHashMap<>(untrustedCluster ? Map.of() : t4.getT6().env());
                    Set<String> lowCodeDestinations = new LinkedHashSet<>(untrustedCluster ? Set.of() : t4.getT6().hosts());
                    // ADR 0109: the host of a bound managed warehouse, re-read at launch (bound connections are already cited).
                    if (!onDevice) {
                        lowCodeDestinations.addAll(bindings.hosts());
                    }
                    // Lot L1: the connections the job cites, and the registry credential of its private image.
                    RunConnections.Destinations connectionDestinations = onDevice ? RunConnections.Destinations.NONE : t4.getT7();
                    Optional<RegistryPullSecret.Auth> registryAuth = untrustedCluster ? Optional.empty() : t4.getT8().getT1();
                    // Turnkey Sqoop: the connection's password in the run's Secret (secretKeyRef), its
                    // destination in the run's egress, the URL and user in the template (SqoopConnections).
                    Optional<SqoopConnections.Resolved> sqoopConnection = untrustedCluster ? Optional.empty() : t4.getT8().getT2();
                    sqoopConnection.ifPresent(c -> {
                        lowCodeSecretData.putAll(c.env());
                        lowCodeDestinations.addAll(c.hosts());
                    });
                    // Kerberized HDFS: the keytab in the run's Secret (kinit init container only), the principal and the
                    // krb5.conf in the template. Never in lowCodeSecretData: its names become variables of the
                    // MAIN container.
                    // Lot K3: towards an untrusted infrastructure, only a Secret of the customer's cluster (nothing leaves graal).
                    Optional<KerberosConnections.Resolved> kerberos = t4.getT8().getT3()
                            .filter(k -> !untrustedCluster || (untrustedInfrastructure != null && k.inCluster()));
                    // The cited Hive metastore: spark_catalog on the customer's metastore, for THIS run (the in-memory job);
                    // the namenode principal of a cited Kerberized hdfs connection, if the job does not set it (lot K1).
                    HiveMetastoreConnections.apply(job, t4.getT8().getT4());
                    List<ResolvedLibrary> secretLibraries = untrustedCluster && !scopedUntrusted ? List.of() : resolvedLibraries;
                    boolean shipsTenantStorage = !onDevice && (!untrustedCluster || scopedUntrusted);

                    String key = Utils.sig40(job.getId(), jobRun.getId());
                    // ADR 0101: at most ONE AssumeRole, BEFORE any Kubernetes object (a refusal leaves nothing behind).
                    String storageAudience = untrustedInfrastructure != null
                            ? "untrusted:" + untrustedInfrastructure.getId()
                            : graal.systems.core.storage.sts.RunStorageCredentials.PLATFORM_AUDIENCE;
                    return runStorageCredentials(tenant, job, secretLibraries, shipsTenantStorage, storageAudience)
                            .publishOn(Schedulers.boundedElastic())
                            .flatMap(storage -> this.kubernetesClientFactory.usingKubeClientWhen(target, kubernetesClient -> {
                                graal.systems.core.storage.sts.TemporaryCredentials sts = storage.orElse(null);
                                String namespace = this.namespaceUtils.getRunNamespace(tenant, target);

//                                Collection<FirewallRule> rulesByTarget = firewallRules.stream()
//                                        .collect(Collectors.groupingBy(FirewallRule::getTarget, Collectors.reducing(new FirewallRule(), (o, o2) -> {
//                                            if (StringUtils.isNotBlank(o.getPorts()) && StringUtils.isNotBlank(o2.getPorts())) {
//                                                o2.setPorts(o2.getPorts() + "," + o.getPorts());
//                                                return o2;
//                                            }
//                                            if (StringUtils.isBlank(o.getPorts())) {
//                                                return o2;
//                                            }
//                                            return o;
//                                        }))).values();

                                Map<String, Object> root = new HashMap<>();
                                root.put("tenant", tenant);
                                root.put("target", target);
                                root.put("infrastructureOrDevice", withTargetAndMetadata);
                                root.put("job", job);
                                root.put("identity", identity);
                                root.put("run", jobRun);
                                graal.systems.system.LogicalDate.of(jobRun).ifPresent(d -> root.put("logicalDate", d));
                                graal.systems.system.RunAttempt.attempt(jobRun).ifPresent(a -> root.put("attempt", a));
                                graal.systems.system.RunAttempt.workflowRun(jobRun).ifPresent(w -> root.put("workflowRunId", w));
                                graal.systems.system.RunAttempt.parameters(jobRun).ifPresent(p -> root.put("workflowParameters", p));
                                graal.systems.system.TriggerContext.trigger(jobRun).ifPresent(t -> root.put("triggerId", t));
                                graal.systems.system.TriggerContext.event(jobRun).ifPresent(t -> root.put("triggerEvent", t));
                                // Counter-review (I): a tenant cluster (device, untrusted infrastructure) receives
                                // no internal address of the platform — neither the internal Keycloak nor a platform IP.
                                root.put("authUrl", untrustedCluster ? StringUtils.defaultString(this.authEndpointPublic) : this.authEndpointInternal);
                                root.put("namespace", namespace);
                                root.put("platformIps", untrustedCluster ? List.of() : this.platformIps);
                                root.put("kubeConfig", kubernetesClient.getConfiguration());
                                root.put("firewallRules", firewallRules);
                                root.put("instanceTypes", instanceTypes);
                                root.put(KEY, key);
                                root.put("toolboxImage", this.runtimeImageResolver.toolbox());
                                // F4.3 (lot L05): the GPU placement of the target and the number of cards of the pod's
                                // instance type. JobManager has already refused a target without a GPU (400);
                                // this is the second barrier, at rendering.
                                if (job.getOptions().isGpu()) {
                                    root.put(GPU_MODEL, gpuModel(withTargetAndMetadata, job, instanceTypes));
                                }
                                // C4: the templates' discriminant, lazy (preLowCode replaces the job).
                                TemplateTypes.withJobType(root);
                                if (untrustedCluster) {
                                    // The API as reached from outside: never the internal URL (nor the metadata one).
                                    Object publicApi = tenant.getMetadata() == null ? null : tenant.getMetadata().any().get("api-endpoint");
                                    root.put("apiInternalUrl", publicApi == null ? "" : publicApi.toString());
                                } else if (StringUtils.isNotBlank(this.apiInternalUrl)) {
                                    root.put("apiInternalUrl", this.apiInternalUrl);
                                }
                                if (this.runTelemetry != null) {
                                    java.util.Set<String> userEnv = job.getOptions() != null && job.getOptions().getEnv() != null
                                            ? job.getOptions().getEnv().keySet() : java.util.Set.of();
                                    Map<String, String> otel = this.runTelemetry.env(tenant, job, jobRun, graal.systems.system.json.JsonTypeNames.of(job.getOptions()), userEnv);
                                    root.put("otel", untrustedCluster ? RunTelemetry.withoutExporter(otel) : otel);
                                }

                                if (withTargetAndMetadata instanceof Device device) {
                                    // ADR 0027: local services of the device, names as properties, absence logged.
                                    this.deviceLocalServices.enrich(kubernetesClient, device.getId(), root);
                                }

                                if (job.getMetadata() == null) {
                                    job.setMetadata(new Metadata());
                                }
                                if (jobRun.getMetadata() == null) {
                                    jobRun.setMetadata(new Metadata());
                                }
                                enrichMetadataWithDebug(job);

                                enrichWithEnv(tenant, job);

                                prepareServiceAccount(root);

                                // ADR 0106, lot H2d: no more "GRAALSYSTEMS" Hive token dropped into a ConfigMap of the
                                // run (tenant metadata `metastore-endpoint`, legacy proprietary metastore);
                                // a Spark job reads the CUSTOMER's metastore through its connection (HiveMetastoreConnections).

                                // The NAME only: the Secret is created after the Job, on which it depends (ownerReference).
                                String credentialsSecret = runCredentialsSecret(tenant, identity, secretLibraries, key);
                                if (kerberos.isPresent()) {
                                    // ADR 0114, K1: the native krb5-renew sidecar requires Kubernetes ≥ 1.29 (otherwise explicit 501).
                                    // Lot K3b: delegation tokens have neither kinit nor sidecar.
                                    if (!kerberos.get().delegationTokens()) {
                                        KerberosConnections.requireNativeSidecar(kubernetesClient);
                                    }
                                    root.put(KerberosConnections.MODEL, kerberos.get().model());
                                    // The NAME carries the Kerberos rendering of the templates (`kerberos?? && runCredentialsSecret??`). Lot
                                    // K3: no key goes into it (Secret of the customer's cluster); with no other entry, the run's
                                    // Secret is not created (createRunCredentialsSecret) and no container cites it.
                                    if (credentialsSecret == null) {
                                        credentialsSecret = runCredentialsSecretName(key);
                                    }
                                }
                                // YARN bridge, distributed mode: this pod is the emulated NodeManager of the ApplicationMaster;
                                // THE APPLICATION's registration token and NMTokens key go into the run's Secret.
                                Optional<String> yarnApplication = untrustedCluster ? Optional.empty() : distributedYarnApplication(job, jobRun);
                                if (yarnApplication.isPresent()) {
                                    byte[] yarnKey = yarnKey();
                                    if (yarnKey == null) {
                                        throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                                                "YARN application in distributed mode without a bridge key (GRAAL_YARN_TOKEN_KEY)");
                                    }
                                    Map<String, Object> yarnNode = new LinkedHashMap<>();
                                    yarnNode.put("applicationId", yarnApplication.get());
                                    yarnNode.put("bridgeUrl", this.yarnNodesUrl);
                                    yarnNode.put("schedulerAddress", this.yarnSchedulerAddress);
                                    root.put("yarnNode", yarnNode);
                                    @SuppressWarnings("unchecked")
                                    Map<String, String> extra = (Map<String, String>) root.computeIfAbsent(RUN_SECRET_EXTRA,
                                            k -> new LinkedHashMap<String, String>());
                                    extra.put("GRAAL_YARN_NM_TOKEN", graal.systems.system.YarnApplicationKeys.nmRegistrationToken(yarnKey, yarnApplication.get()));
                                    extra.put("GRAAL_YARN_NM_KEY", graal.systems.system.YarnApplicationKeys.nmKey(yarnKey, yarnApplication.get()));
                                    if (credentialsSecret == null) {
                                        credentialsSecret = runCredentialsSecretName(key);
                                    }
                                }
                                // SEC-4: the metrics credentials also go through the run's Secret, which then
                                // exists even without identity or library.
                                // An untrusted infrastructure does not receive the metrics credentials that the platform
                                // may have set in its metadata: the run runs, its metrics are not sent.
                                Map<String, String> metricsSecret = untrustedInfrastructure != null ? Map.of() : metricsCredentials(withTargetAndMetadata);
                                if (credentialsSecret == null && !metricsSecret.isEmpty()) {
                                    credentialsSecret = runCredentialsSecretName(key);
                                }
                                // Counter-review (C): a hadoop job on the tenant's S3 datalake read its keys IN CLEAR
                                // in the spec of `fetch-job-xml`. They go through the run's Secret (secretKeyRef), and
                                // never to a tenant cluster (refused above, or omitted for a device).
                                // ADR 0101: with STS, the TEMPORARY staging credentials (read) — stored separately
                                // (RUN_SECRET_STORAGE): the second barrier of an untrusted infrastructure does not count them
                                // among "the run's secrets", they are meant for it when `allow-untrusted` is true.
                                Map<String, String> datalakeSecret = untrustedCluster && sts == null ? Map.of() : hadoopDatalakeSecret(job, tenant, sts);
                                if (!datalakeSecret.isEmpty()) {
                                    if (credentialsSecret == null) {
                                        credentialsSecret = runCredentialsSecretName(key);
                                    }
                                    String bucketOfSecret = sts != null ? RUN_SECRET_STORAGE : RUN_SECRET_ALWAYS;
                                    Map<String, String> always = new LinkedHashMap<>();
                                    if (root.get(bucketOfSecret) instanceof Map<?, ?> existing) {
                                        existing.forEach((k, v) -> always.put(String.valueOf(k), String.valueOf(v)));
                                    }
                                    always.putAll(datalakeSecret);
                                    root.put(bucketOfSecret, always);
                                    root.put("datalakeS3Secret", true);
                                    if (sts != null) {
                                        // 3b: the staging user is the one graal computes for this job.
                                        root.put("hadoopStagingUser", RunStorageScopes.stagingUser(tenant, job));
                                        root.put("datalakeS3SessionToken", true);
                                    }
                                }
                                if (sts != null && secretLibraries.stream().anyMatch(l -> l.getLibrary() instanceof FileLibrary)) {
                                    root.put(RUN_STORAGE_SESSION, true);
                                }
                                // ADR 0071, addendum of 2026-11-04: the run of a connection test. The run.sh is that of the
                                // probe (prePython), the connection's secret goes into the run's Secret (secretKeyRef) — never to
                                // a tenant cluster.
                                if (connectionTest.isPresent() && graal.systems.system.ConnectionTestRuns.kerberos(connectionTest.get().connection())) {
                                    // ADR 0114, lot K4: a KERBERIZED connection. The ticket is that of a run citing it
                                    // (KerberosConnections, `kerberos` model above: kinit + krb5-renew, keytab in the run's
                                    // Secret only); the probe receives NO secret (no GRAAL_PROBE_SECRET), only the
                                    // type's action, on the runtime image that carries its client.
                                    DataConnection tested = connectionTest.get().connection();
                                    if (kerberos.isEmpty()) {
                                        throw StandardErrorCodes.JOB_INVALID.wrapAsException(graal.systems.system.ConnectionTestRuns.NOT_A_PUBLIC_JOB);
                                    }
                                    if (root.get(KerberosConnections.MODEL) instanceof Map<?, ?> ticket) {
                                        @SuppressWarnings("unchecked")
                                        Map<String, Object> model = (Map<String, Object>) ticket;
                                        model.put("tries", KerberosConnections.TEST_KINIT_TRIES);
                                    }
                                    root.put(graal.systems.system.ConnectionTestRuns.MODEL, graal.systems.system.ConnectionTestRuns.kerberosModel(tested,
                                            DataConnection.HIVE_METASTORE.equals(tested.getType()) ? HiveMetastoreConnections.conf(tested) : Map.of()));
                                    root.put(CONNECTION_PROBE_IMAGE, this.runtimeImageResolver.require(KerberosConnections.probeImage(tested.getType())));
                                } else if (connectionTest.isPresent()) {
                                    graal.systems.system.ConnectionTestRuns.Launch launch = connectionTest.get();
                                    boolean withSecret = launch.secret() != null;
                                    if (withSecret && untrustedCluster) {
                                        throw StandardErrorCodes.INFRASTRUCTURE_NOT_TRUSTED.wrapAsException(withTargetAndMetadata.getId(),
                                                "the secret of the tested connection");
                                    }
                                    root.put(graal.systems.system.ConnectionTestRuns.MODEL, graal.systems.system.ConnectionTestRuns.model(launch.connection(), withSecret));
                                    if (withSecret) {
                                        Map<String, String> always = new LinkedHashMap<>();
                                        if (root.get(RUN_SECRET_ALWAYS) instanceof Map<?, ?> existing) {
                                            existing.forEach((k, v) -> always.put(String.valueOf(k), String.valueOf(v)));
                                        }
                                        always.put(graal.systems.system.ConnectionTestRuns.SECRET_ENV, launch.secret());
                                        root.put(RUN_SECRET_ALWAYS, always);
                                        if (credentialsSecret == null) {
                                            credentialsSecret = runCredentialsSecretName(key);
                                        }
                                    }
                                }
                                // ADR 0109: the BOUND connections. Secret values and files go into the run's Secret
                                // (keys `binding.<NAME>`), read by secretKeyRef or mounted read-only in the main
                                // container; the rest in clear. Untrusted cluster: refused above.
                                if (!bindings.isEmpty()) {
                                    root.put(ConnectionBindings.MODEL, bindings.model());
                                    if (bindings.hasSecretMaterial()) {
                                        Map<String, String> always = new LinkedHashMap<>();
                                        if (root.get(RUN_SECRET_ALWAYS) instanceof Map<?, ?> existing) {
                                            existing.forEach((k, v) -> always.put(String.valueOf(k), String.valueOf(v)));
                                        }
                                        always.putAll(bindings.secretData());
                                        root.put(RUN_SECRET_ALWAYS, always);
                                        if (credentialsSecret == null) {
                                            credentialsSecret = runCredentialsSecretName(key);
                                        }
                                    }
                                }
                                if (credentialsSecret != null) {
                                    root.put("runCredentialsSecret", credentialsSecret);
                                }
                                if (!metricsSecret.isEmpty()) {
                                    root.put("metricsCredentials", true);
                                }
                                // The main container reads AWS_* by secretKeyRef (job.yaml.ftl), the endpoint in clear.
                                t4.getT5().filter(s3 -> !untrustedCluster).ifPresent(s3 -> {
                                    root.put("lowcodeS3", true);
                                    root.put("lowcodeS3Endpoint", s3.endpoint());
                                    // Hadoop / Sqoop: the run's S3A configuration (without credentials: environment
                                    // provider), written by run.sh (HadoopS3Access).
                                    if (HadoopS3Access.applies(job.getOptions())) {
                                        root.put(HadoopS3Access.MODEL, HadoopS3Access.properties(s3));
                                    }
                                });
                                sqoopConnection.filter(c -> c.url() != null)
                                        .ifPresent(c -> root.put(SqoopConnections.MODEL, c.model()));
                                // Hadoop assessment: URLs and a user, no secret (HadoopAssessSources).
                                root.putAll(t4.getT8().getT5());
                                // The NAMES only (LOWCODE_SECRET_<ID>): the values go into the run's Secret.
                                if (!lowCodeSecretData.isEmpty()) {
                                    root.put("lowcodeSecrets", List.copyOf(lowCodeSecretData.keySet()));
                                }
                                // The run's egress to the ONLY destinations of these secrets and of the project's
                                // declared connections (lot L07: HDFS, public API) — /32 resolved now:
                                // without it, the declared database was as closed as the others.
                                // Lot L1 (ADR 0083 §2): every job type, through the cited connections. A
                                // `<svc>.<ns>.svc` host becomes a namespace + port rule (never an ipBlock), an
                                // `http` connection an exact FQDN (CiliumNetworkPolicy), the rest /32.
                                Set<String> allDestinations = new java.util.LinkedHashSet<>(lowCodeDestinations);
                                allDestinations.addAll(connectionDestinations.hostPorts());
                                // kafka-mirror (ADR 0105, H10): the brokers of both streams, and only them.
                                allDestinations.addAll(KafkaMirrorSources.destinations(root));
                                RunConnections.Destinations classified = RunConnections.classify(allDestinations);
                                Set<String> clusterPorts = new java.util.LinkedHashSet<>(classified.clusterPorts());
                                clusterPorts.addAll(connectionDestinations.clusterPorts());
                                List<Map<String, Object>> extraEgress = new java.util.ArrayList<>();
                                if (!classified.hostPorts().isEmpty()) {
                                    extraEgress.addAll(LowCodeEgress.resolve(classified.hostPorts()));
                                }
                                // ADR 0114, K2 (PR 3): the KDCs of a DECLARED realm, under the destination policy
                                // (allowed-cidrs) — never loopback, link-local or a private address that is not opened.
                                if (!connectionDestinations.realmKdcs().isEmpty()) {
                                    extraEgress.addAll(KerberosRealmEgress.resolve(connectionDestinations.realmKdcs(),
                                            graal.systems.core.net.DestinationPolicy.of(this.connectionsAllowedCidrs),
                                            graal.systems.system.KerberosKdcs.clusterAddresses(this.kerberosClusterCidrs),
                                            message -> StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(message)));
                                }
                                // Pinned `http` connection (2026-10-27, DataConnection#address): the name resolved BY THE POD
                                // (hostAliases) to the declared address, and a /32 egress on its port — neither DNS nor FQDN.
                                if (!connectionDestinations.pinned().isEmpty()) {
                                    List<Map<String, Object>> aliases = new java.util.ArrayList<>();
                                    for (RunConnections.Pinned pin : connectionDestinations.pinned()) {
                                        extraEgress.add(new java.util.LinkedHashMap<>(Map.of(
                                                "cidr", pin.address() + (pin.address().contains(":") ? "/128" : "/32"),
                                                "ports", List.of(pin.port()))));
                                        aliases.add(Map.of("ip", pin.address(), "host", pin.host()));
                                    }
                                    root.put("runHostAliases", aliases);
                                }
                                if (!extraEgress.isEmpty()) {
                                    root.put(RunNetworkPolicies.EXTRA_EGRESS, extraEgress);
                                }
                                if (!clusterPorts.isEmpty()) {
                                    root.put(RunNetworkPolicies.EXTRA_NAMESPACES, RunConnections.namespaceRules(clusterPorts,
                                            java.util.Arrays.asList(namespace, this.runNetworkPolicies.platformNamespace(), this.ingressNamespace)));
                                }
                                // Lot KG1: egress to the pods of the tenant's MANAGED KDC (container port, KDC
                                // labels), set by the platform — even when it lives in the execution namespace.
                                if (kerberos.isPresent() && kerberos.get().egress() != null) {
                                    List<Object> namespaces = new java.util.ArrayList<>();
                                    if (root.get(RunNetworkPolicies.EXTRA_NAMESPACES) instanceof List<?> existing) {
                                        namespaces.addAll(existing);
                                    }
                                    namespaces.add(kerberos.get().egress());
                                    root.put(RunNetworkPolicies.EXTRA_NAMESPACES, namespaces);
                                }
                                if (!connectionDestinations.fqdns().isEmpty()) {
                                    root.put(RunNetworkPolicies.EXTRA_FQDNS, List.copyOf(connectionDestinations.fqdns()));
                                }
                                // Lot L1 (ADR 0083 §1): the ONLY pull Secret of a run, `<key>-pull`, created below.
                                registryAuth.ifPresent(auth -> root.put("runnerImagePullSecret", RegistryPullSecret.name(key)));

                                return preRun(tenant, job, jobRun, withTargetAndMetadata, identity, instanceTypes, target, key, resolvedLibraries, kubernetesClient, namespace, root)
                                        .then(enrichWithInitContainers(tenant, job, jobRun, root, resolvedLibraries)
                                                .map(model -> Tuples.of(kubernetesClient, model)));
                            })
                            .map(t -> {
                                KubernetesClient kubernetesClient = t.getT1();
                                String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                                Map<String, Object> root = t.getT2();

                                this.networkUtils.prepareNetworkPolicies(target, kubernetesClient, root, namespace);

                                // THIS run's cluster must be watched BEFORE the Job finishes there:
                                // otherwise the `complete` event goes unnoticed, no usage is written and
                                // the costs stay empty. Idempotent.
                                if (this.runEventWatcher != null) {
                                    if (withTargetAndMetadata instanceof Infrastructure infra) {
                                        // The watcher reads the infrastructure's owner itself (shared: all tenants).
                                        this.runEventWatcher.ensureWatched(infra.getId(), infra.getName(), target);
                                    } else {
                                        // A device's cluster belongs to ITS tenant: the watcher only accepts its runs there.
                                        this.runEventWatcher.ensureWatched(withTargetAndMetadata.getId(), withTargetAndMetadata.getId(),
                                                target, tenant.getId());
                                    }
                                }

                                // The main container image: resolved AFTER preRun, because preLowCode
                                // replaces `job` in the model with the translated job (spark, python…).
                                // ADR 0114, K4: the run of the test of a Kerberized connection runs on the image of the action's client.
                                root.put("image", root.get(CONNECTION_PROBE_IMAGE) instanceof String probeImage ? probeImage
                                        : this.runtimeImageResolver.resolve((Job) root.get("job")));

                                // Second barrier (2026-10-24): what preRun wanted to put into the run's Secret (warehouse
                                // or git password, YARN bridge keys…) does not go to an untrusted infrastructure.
                                if (untrustedInfrastructure != null && (root.get(RUN_SECRET_EXTRA) instanceof Map<?, ?> extra && !extra.isEmpty()
                                        || root.get(RUN_SECRET_ALWAYS) instanceof Map<?, ?> always && !always.isEmpty())) {
                                    throw StandardErrorCodes.INFRASTRUCTURE_NOT_TRUSTED.wrapAsException(untrustedInfrastructure.getId(),
                                            "the secrets of the run (passwords, bridge keys)");
                                }

                                // job — behind ITS NetworkPolicy (ADR 0019): created BEFORE the Job, then
                                // recreated owned by it (RunNetworkPolicies#deploy). Ingress: the run's pods
                                // only, continuous job included — it has had no Ingress since 2026-11-26
                                // (Vincent's decision B, ADR 0018), hence no more opening to the ingress namespace.
                                HasMetadata owner = this.runNetworkPolicies.deploy(kubernetesClient, this.freemarkerRenderer,
                                        root, namespace, key, null,
                                        () -> job.isContinuous()
                                                ? deployContinuousJob(job, kubernetesClient, namespace, root)
                                                : deployJob(job, kubernetesClient, namespace, root));
                                // Flink standalone, Beam on FlinkRunner: the run's cluster, owned by its Job.
                                if (root.get(RunFlinkCluster.MODEL) != null) {
                                    RunFlinkCluster.deploy(kubernetesClient, this.freemarkerRenderer, root, namespace, owner);
                                }
                                Map<String, String> secretExtra = new LinkedHashMap<>(lowCodeS3Secret);
                                secretExtra.putAll(lowCodeSecretData);
                                if (root.get(RUN_SECRET_EXTRA) instanceof Map<?, ?> fromPreRun) {
                                    fromPreRun.forEach((k, v) -> secretExtra.put(String.valueOf(k), String.valueOf(v)));
                                }
                                Map<String, String> always = new LinkedHashMap<>(untrustedInfrastructure != null ? Map.of() : metricsCredentials(withTargetAndMetadata));
                                if (root.get(SPARK_AUTH_SECRET) instanceof String sparkAuth) {
                                    always.put(SparkDistributedMode.AUTH_SECRET_KEY, sparkAuth);
                                }
                                if (root.get(RUN_SECRET_ALWAYS) instanceof Map<?, ?> fromPreRun) {
                                    fromPreRun.forEach((k, v) -> always.put(String.valueOf(k), String.valueOf(v)));
                                }
                                // ADR 0114, K2 (PR 3): GRAAL_KRB5_PASSWORD for a `password` identity, otherwise GRAAL_KRB5_KEYTAB.
                                // Lot K3: a Secret of the customer's cluster NEVER goes into the run's Secret (graal has not read it).
                                kerberos.filter(k -> !k.inCluster()).ifPresent(k -> always.put(k.secretKey(), k.keytab()));
                                if (root.get(RUN_SECRET_STORAGE) instanceof Map<?, ?> storageSecret) {
                                    storageSecret.forEach((k, v) -> always.put(String.valueOf(k), String.valueOf(v)));
                                }
                                try {
                                    createRunCredentialsSecret(kubernetesClient, tenant, job, jobRun, identity, secretLibraries, namespace, key, owner, secretExtra, always, storage.orElse(null));
                                    if (registryAuth.isPresent()) {
                                        RegistryPullSecret.create(kubernetesClient, tenant, job, jobRun.getId(), namespace, key, owner, registryAuth.get());
                                    }

                                    if (job.getOptions() instanceof SparkOptions) {
                                        postSpark(kubernetesClient, tenant, job, jobRun, namespace, root, key);
                                    }
                                    // The run's standalone cluster: distributed spark, hive and apachesqoop (ADR 0047, 0105 H7).
                                    if (root.get(SPARK_DISTRIBUTED) != null && owner != null) {
                                        createSparkDistributedResources(kubernetesClient, this.freemarkerRenderer, root, namespace, owner);
                                    }
                                    // Its Secrets exist: the suspended Job resumes, its pods start now.
                                    if (RunJobSuspension.isSuspended(owner)) {
                                        RunJobSuspension.resume(kubernetesClient, namespace, owner);
                                    }
                                } catch (RuntimeException e) {
                                    if (RunJobSuspension.isSuspended(owner)) {
                                        RunJobSuspension.abandon(kubernetesClient, namespace, owner, e);
                                    }
                                    throw e;
                                }

                                return jobRun;
                            }));
                }))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * The run's TEMPORARY credentials (ADR 0101), or empty: STS off, nothing from the tenant's storage to hand over,
     * or a cluster that must receive nothing. An STS refusal becomes the explicit launch error
     * ({@code RUN_STORAGE_CREDENTIALS_UNAVAILABLE} 503 + {@code Retry-After}, or {@code
     * RUN_STORAGE_CREDENTIALS_REFUSED} 400).
     */
    Mono<Optional<graal.systems.core.storage.sts.TemporaryCredentials>> runStorageCredentials(Tenant tenant, Job job,
                                                                                              List<ResolvedLibrary> libraries, boolean ships) {
        return runStorageCredentials(tenant, job, libraries, ships, graal.systems.core.storage.sts.RunStorageCredentials.PLATFORM_AUDIENCE);
    }

    /** Same, naming where the credentials will be handed over (cache key: never shared between trusted and untrusted). */
    Mono<Optional<graal.systems.core.storage.sts.TemporaryCredentials>> runStorageCredentials(Tenant tenant, Job job,
                                                                                              List<ResolvedLibrary> libraries, boolean ships,
                                                                                              String audience) {
        if (!ships || !this.runStorageCredentials.enabled() || !RunStorageScopes.needsTenantStorage(tenant, job, libraries)) {
            return Mono.just(Optional.empty());
        }
        graal.systems.core.storage.sts.RunStorageScope scope;
        try {
            scope = RunStorageScopes.of(tenant, job, libraries);
        } catch (graal.systems.core.storage.sts.RunStorageCredentialsException e) {
            return Mono.error(RunStorageErrors.named(e));
        } catch (IllegalArgumentException e) {
            return Mono.error(RunStorageErrors.ungrantable(e));
        } catch (RuntimeException e) {
            return Mono.error(e);
        }
        java.time.Duration runDuration = java.time.Duration.ofSeconds(job.getTimeoutSeconds() == null ? 3600L : Math.max(0L, job.getTimeoutSeconds()));
        return this.runStorageCredentials.credentials(tenant.getId(), audience, scope, runDuration)
                .map(Optional::of)
                .onErrorMap(graal.systems.core.storage.sts.RunStorageCredentialsException.class, RunStorageErrors::named);
    }

    /** Keys of the run's Secret where a hadoop job reads the credentials of the tenant's S3 datalake (secretKeyRef). */
    static final String RUN_CREDENTIALS_DATALAKE_ACCESS_KEY_ID = "GRAAL_DATALAKE_ACCESS_KEY_ID";
    static final String RUN_CREDENTIALS_DATALAKE_SECRET_ACCESS_KEY = "GRAAL_DATALAKE_SECRET_ACCESS_KEY";

    static final String RUN_CREDENTIALS_DATALAKE_SESSION_TOKEN = "GRAAL_DATALAKE_SESSION_TOKEN";

    /** The credentials of the tenant's S3 datalake for a hadoop job, empty otherwise (counter-review of 2026-10-24, C). */
    static Map<String, String> hadoopDatalakeSecret(Job job, Tenant tenant) {
        return hadoopDatalakeSecret(job, tenant, null);
    }

    /** With {@code sts} (ADR 0101): the run's TEMPORARY credentials (read on the job's staging), never the lake keys. */
    static Map<String, String> hadoopDatalakeSecret(Job job, Tenant tenant, graal.systems.core.storage.sts.TemporaryCredentials sts) {
        if (!graal.systems.system.UntrustedClusters.hadoopDatalakeKeys(job, tenant)) {
            return Map.of();
        }
        Map<String, String> data = new LinkedHashMap<>();
        if (sts != null) {
            data.put(RUN_CREDENTIALS_DATALAKE_ACCESS_KEY_ID, sts.accessKeyId());
            data.put(RUN_CREDENTIALS_DATALAKE_SECRET_ACCESS_KEY, sts.secretAccessKey());
            data.put(RUN_CREDENTIALS_DATALAKE_SESSION_TOKEN, sts.sessionToken());
            return data;
        }
        Object id = tenant.getMetadata().any().get("datalake-blob-storage-access-id");
        Object secret = tenant.getMetadata().any().get("datalake-blob-storage-access-secret");
        if (id != null && secret != null) {
            data.put(RUN_CREDENTIALS_DATALAKE_ACCESS_KEY_ID, id.toString());
            data.put(RUN_CREDENTIALS_DATALAKE_SECRET_ACCESS_KEY, secret.toString());
        }
        return data;
    }

    /**
     * What the launch resolved and an UNTRUSTED infrastructure will not receive (review of 2026-10-24):
     * the list feeds the explicit refusal {@code INFRASTRUCTURE_NOT_TRUSTED}.
     */
    static List<String> withheldOnUntrustedInfrastructure(Tenant tenant, Job job, JobRun jobRun, Identity identity, List<ResolvedLibrary> libraries,
                                                         boolean objectStorageKeys, boolean platformSecrets,
                                                         boolean registryCredentials, boolean connectionPassword) {
        return withheldOnUntrustedInfrastructure(tenant, job, jobRun, identity, libraries, objectStorageKeys, platformSecrets,
                registryCredentials, connectionPassword, false);
    }

    /**
     * @param scopedTenantStorage true when the libraries and hadoop staging go out as bounded TEMPORARY
     *                            credentials (ADR 0101, {@code graal.storage.sts.allow-untrusted}): they are no
     *                            longer held back. The keys of a BUCKET (low-code, s3a, SAS: {@code
     *                            objectStorageKeys}) still are.
     */
    static List<String> withheldOnUntrustedInfrastructure(Tenant tenant, Job job, JobRun jobRun, Identity identity, List<ResolvedLibrary> libraries,
                                                         boolean objectStorageKeys, boolean platformSecrets,
                                                         boolean registryCredentials, boolean connectionPassword,
                                                         boolean scopedTenantStorage) {
        Set<String> withheld = new LinkedHashSet<>();
        if (!scopedTenantStorage && graal.systems.system.UntrustedClusters.hadoopDatalakeKeys(job, tenant)) {
            withheld.add("the object storage keys of the tenant");
        }
        if (identity != null) {
            withheld.add("the job identity");
        }
        if (objectStorageKeys || (!scopedTenantStorage && libraries != null && libraries.stream().anyMatch(l -> l.getLibrary() instanceof FileLibrary))) {
            withheld.add("the object storage keys of the tenant");
        }
        if (platformSecrets) {
            withheld.add("the platform secrets referenced by the job");
        }
        if (registryCredentials) {
            withheld.add("the registry credentials");
        }
        if (connectionPassword) {
            withheld.add("a connection password");
        }
        if (job.getOptions() instanceof DatabaseMigrationOptions) {
            withheld.add("the database migration password");
        }
        if (graal.systems.system.GitRepositories.password(job.getOptions()).isPresent()) {
            withheld.add("the git password");
        }
        if (distributedYarnApplication(job, jobRun).isPresent()) {
            withheld.add("the YARN bridge keys");
        }
        return List.copyOf(withheld);
    }

    private byte[] yarnKey() {
        if (StringUtils.isBlank(this.yarnTokenKey) || this.yarnTokenKey.getBytes(java.nio.charset.StandardCharsets.UTF_8).length < 32) {
            return null;
        }
        return this.yarnTokenKey.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * The distributed-mode YARN application that this run carries: bridge job (labels {@code
     * graal.systems/yarn-bridge}), parameter = application description (base64, set by graal-api) in {@code
     * distributed} mode.
     */
    static Optional<String> distributedYarnApplication(Job job, JobRun run) {
        if (job.getLabels() == null || StringUtils.isBlank(job.getLabels().get(graal.systems.system.YarnBridgeMetadata.LABEL_BRIDGE))
                || run.getParameters() == null || run.getParameters().isEmpty()) {
            return Optional.empty();
        }
        try {
            String json = new String(java.util.Base64.getDecoder().decode(run.getParameters().get(0).trim()),
                    java.nio.charset.StandardCharsets.UTF_8);
            tools.jackson.databind.JsonNode app = tools.jackson.databind.json.JsonMapper.builder().build().readTree(json);
            String id = app.path("application_id").asString("");
            if ("distributed".equals(app.path("mode").asString("")) && id.matches("application_\\d{1,19}_\\d{1,10}")) {
                return Optional.of(id);
            }
        } catch (RuntimeException e) {
            log.warn("Parameter of run {} unreadable as a YARN application: {}", run.getId(), e.getMessage());
        }
        return Optional.empty();
    }

    /**
     * YARN bridge, distributed mode (ADR 0054, phase 2): one pod per container requested by the
     * ApplicationMaster, each a single-pod Job ({@code yarn.container.job.yaml.ftl}) owned by the run's main Job,
     * under its NetworkPolicy, with the S3 credentials and the NodeManager token of the run's Secret. The main
     * Job must exist (the run is launched); an already created slot is not recreated.
     */
    @Override
    public Mono<Integer> createYarnContainers(Tenant tenant, Job job, JobRun run, String applicationId,
                                              List<graal.systems.system.adapter.YarnContainerSchedulerAdapter.ContainerSpec> specs) {
        if (yarnKey() == null) {
            return Mono.error(new FeatureDisabledException("yarn-bridge"));
        }
        if (!applicationId.equals(distributedYarnApplication(job, run).orElse(null))) {
            return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException("run without a distributed YARN application " + applicationId));
        }
        return Mono.zip(getTarget(tenant, run.getInfrastructureId(), run.getDeviceId()), lowCodeS3(tenant, job, run))
                .publishOn(Schedulers.boundedElastic())
                .flatMap(t -> {
                    WithTargetAndMetadata target = t.getT1();
                    if (graal.systems.system.UntrustedClusters.isUntrusted(target) || t.getT2().isEmpty()) {
                        return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                                "YARN containers: bridge infrastructure and bucket required"));
                    }
                    String endpoint = t.getT2().get().endpoint();
                    String key = Utils.sig40(job.getId(), run.getId());
                    return this.kubernetesClientFactory.usingKubeClientWhen((KubernetesTarget) target.getTarget(), client -> Mono.fromCallable(() -> {
                        String namespace = this.namespaceUtils.getRunNamespace(tenant, (KubernetesTarget) target.getTarget());
                        io.fabric8.kubernetes.api.model.batch.v1.Job main = client.batch().v1().jobs().inNamespace(namespace)
                                .withName(key + "-job").get();
                        if (main == null) {
                            throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("run " + run.getId() + " has no main Job");
                        }
                        int created = 0;
                        for (graal.systems.system.adapter.YarnContainerSchedulerAdapter.ContainerSpec spec : specs) {
                            String name = key + "-yc-" + spec.slot();
                            if (client.batch().v1().jobs().inNamespace(namespace).withName(name).get() != null) {
                                continue;
                            }
                            Map<String, Object> root = new HashMap<>();
                            root.put(KEY, key);
                            root.put("namespace", namespace);
                            root.put("tenant", tenant);
                            root.put("job", job);
                            root.put("run", run);
                            root.put("slot", spec.slot());
                            root.put("memoryMb", spec.memoryMb());
                            root.put("vcores", spec.vcores());
                            // the JVM of the emulated NodeManager (192 MB) and its margin, on top of the container
                            root.put("podMemoryMb", spec.memoryMb() + 384);
                            root.put("image", this.runtimeImageResolver.resolve(job));
                            root.put("applicationId", applicationId);
                            root.put("bridgeUrl", this.yarnNodesUrl);
                            root.put("schedulerAddress", this.yarnSchedulerAddress);
                            root.put("s3Endpoint", endpoint == null ? "" : endpoint);
                            root.put("runCredentialsSecret", runCredentialsSecretName(key));
                            root.put("runnerServiceAccount", this.runnerServiceAccount);
                            if (this.runTelemetry != null) {
                                // The YARN containers of a run carry the same OTEL_* as its main pod.
                                root.put("otel", this.runTelemetry.env(tenant, job, run, graal.systems.system.json.JsonTypeNames.of(job.getOptions()),
                                        job.getOptions() != null && job.getOptions().getEnv() != null ? job.getOptions().getEnv().keySet() : java.util.Set.of()));
                            }
                            io.fabric8.kubernetes.api.model.batch.v1.Job pod = client.batch().v1().jobs().inNamespace(namespace)
                                    .load(this.freemarkerRenderer.renderFromTemplate("yarn.container.job.yaml.ftl", root)).item();
                            pod.getMetadata().setOwnerReferences(List.of(new io.fabric8.kubernetes.api.model.OwnerReferenceBuilder()
                                    .withApiVersion("batch/v1").withKind("Job").withName(main.getMetadata().getName())
                                    .withUid(main.getMetadata().getUid()).withBlockOwnerDeletion(false).withController(false)
                                    .build()));
                            client.batch().v1().jobs().inNamespace(namespace).resource(pod).create();
                            created++;
                        }
                        log.info("Run {} (YARN application {}): {} container pod(s) created", run.getId(), applicationId, created);
                        return created;
                    }));
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    private HasMetadata deployContinuousJob(Job job, KubernetesClient kubernetesClient, String namespace, Map<String, Object> root) {

        if (!(job.getOptions() instanceof DockerOptions)) {
            throw new RuntimeException("Continuous jobs for " + job.getClass().getSimpleName() + "is current not supported");
        }
        io.fabric8.kubernetes.api.model.apps.Deployment deployment = kubernetesClient.apps().deployments().inNamespace(namespace)
                .load(this.freemarkerRenderer.renderFromTemplate("continuous.job.deployment.yaml.ftl", root))
                .item();
        io.fabric8.kubernetes.api.model.apps.Deployment created = kubernetesClient.apps().deployments().inNamespace(namespace).resource(deployment).create();
        deployContinuousCompanions(kubernetesClient, this.freemarkerRenderer, root, namespace, created);
        return created;
    }

    /**
     * The Service of a continuous docker job, OWNED by its Deployment: the garbage collector deletes it with it.
     * A refused Service removes the Deployment (no half-deployed service) and the error propagates.
     *
     * <p>No Ingress since 2026-11-26 (Vincent's decision B, ADR 0018, clarification of 2026-11-26): the
     * {@code graal-scheduler} Role does not grant Ingresses ({@code deploy/install/graal-run-rbac.yaml}, k3d,
     * paved road — creation returned 403 since #934), and granting them would have made cert-manager put a TLS
     * Secret into {@code graal-run} (rule 9 of {@code backend/CLAUDE.md}). The service is reachable INSIDE the
     * cluster only: ClusterIP Service {@code continuous-job-<job id>.<namespace>.svc}, port 8080 → {@code
     * options.port} of the container. The run's NetworkPolicy only admits pods of the SAME run there; a cluster
     * operator can go through {@code kubectl port-forward} (not replayed). No public URL. Static for {@code
     * ContinuousJobDeploymentTest}.</p>
     */
    static void deployContinuousCompanions(KubernetesClient kubernetesClient, FreemarkerRenderer freemarkerRenderer,
                                           Map<String, Object> root, String namespace, HasMetadata owner) {
        List<OwnerReference> ownedBy = List.of(new OwnerReferenceBuilder()
                .withApiVersion(owner.getApiVersion())
                .withKind(owner.getKind())
                .withName(owner.getMetadata().getName())
                .withUid(owner.getMetadata().getUid())
                .build());
        try {
            io.fabric8.kubernetes.api.model.Service service = kubernetesClient.services().inNamespace(namespace)
                    .load(freemarkerRenderer.renderFromTemplate("continuous.job.service.yaml.ftl", root))
                    .item();
            service.getMetadata().setOwnerReferences(ownedBy);
            kubernetesClient.services().inNamespace(namespace).resource(service).create();
        } catch (RuntimeException e) {
            log.error("Continuous job {}: Service refused, Deployment {} is deleted", root.get(KEY), owner.getMetadata().getName(), e);
            try {
                kubernetesClient.apps().deployments().inNamespace(namespace).withName(owner.getMetadata().getName()).delete();
            } catch (RuntimeException deletion) {
                log.warn("Deployment {} not deleted after its Service was refused", owner.getMetadata().getName(), deletion);
            }
            throw e;
        }
    }

    private HasMetadata deployJob(Job job, KubernetesClient kubernetesClient, String namespace, Map<String, Object> root) {
        // ADR 0097: a runtime image build has its OWN template (two containers, nothing of the run graph
        // of an ordinary job); job.yaml.ftl still cannot render the `runtime` type (debt 53).
        String template = job.getOptions() instanceof RuntimeOptions ? "runtime-build.yaml.ftl" : "job.yaml.ftl";
        io.fabric8.kubernetes.api.model.batch.v1.Job job1 = kubernetesClient.batch().jobs().inNamespace(namespace)
                .load(this.freemarkerRenderer.renderFromTemplate(template, root))
                .item();
        if (this.suspendUntilSecrets) {
            RunJobSuspension.suspend(job1);
        }
        io.fabric8.kubernetes.api.model.batch.v1.Job created = kubernetesClient.batch().v1().jobs().inNamespace(namespace).resource(job1).create();
        if (root.get(DistributedTrainingMode.MODEL) != null) {
            deployDistributedService(kubernetesClient, this.freemarkerRenderer, root, namespace, created);
        }
        return created;
    }

    /**
     * The headless Service of a distributed training (ADR 0048), created AFTER the indexed Job with an
     * {@code ownerReference} to it: the garbage collector destroys it with the Job (TTL, stop, cleanup),
     * with no verb beyond {@code services create} (Role {@code graal-scheduler}). The pods that
     * start before it wait for their name ({@code distributed.prelude.sh.ftl}). If it is refused,
     * the Job is deleted (by name) and the error propagates: the run fails at launch, no pod
     * waits for nothing for an impossible rendezvous. Static for {@code DistributedRunObjectsTest}.
     */
    static io.fabric8.kubernetes.api.model.Service deployDistributedService(KubernetesClient kubernetesClient, FreemarkerRenderer freemarkerRenderer,
                                                                            Map<String, Object> root, String namespace, HasMetadata owner) {
        try {
            io.fabric8.kubernetes.api.model.Service service = kubernetesClient.services().inNamespace(namespace)
                    .load(freemarkerRenderer.renderFromTemplate("distributed.service.yaml.ftl", root))
                    .item();
            service.getMetadata().setOwnerReferences(List.of(new io.fabric8.kubernetes.api.model.OwnerReferenceBuilder()
                    .withApiVersion(owner.getApiVersion())
                    .withKind(owner.getKind())
                    .withName(owner.getMetadata().getName())
                    .withUid(owner.getMetadata().getUid())
                    .build()));
            return kubernetesClient.services().inNamespace(namespace).resource(service).create();
        } catch (RuntimeException e) {
            log.error("Headless service of run {} refused: deleting Job {}", root.get(KEY), owner.getMetadata().getName(), e);
            try {
                kubernetesClient.batch().v1().jobs().inNamespace(namespace).withName(owner.getMetadata().getName()).delete();
            } catch (RuntimeException ignored) {
                log.warn("Job {} not deleted after its Service was refused", owner.getMetadata().getName(), ignored);
            }
            throw e;
        }
    }

    /** The key of the GPU model of the templates (F4.3, lot L05). */
    static final String GPU_MODEL = "gpu";

    /**
     * The {@code gpu} model: extended resource, number of cards (those of the pod's instance type),
     * node selector and tolerations DECLARED by the infrastructure ({@link GpuScheduling}). A target
     * without a GPU, or an instance type without a card, is refused here too (second barrier). Static
     * for rendering tests.
     */
    static Map<String, Object> gpuModel(WithTargetAndMetadata target, Job job, Map<String, InstanceType> instanceTypes) {
        GpuScheduling gpu = GpuScheduling.of(target).orElseThrow(() -> StandardErrorCodes.GPU_UNAVAILABLE.wrapAsException(
                "target " + target.getId() + " declares no GPU node (metadata.gpu.enabled)"));
        String podType = GpuScheduling.podInstanceType(job.getOptions());
        InstanceType pod = podType == null || instanceTypes == null ? null : instanceTypes.get(podType);
        if (pod == null || pod.getGpus() < 1) {
            throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("instance type " + podType + " has no GPU, the job asks for one");
        }
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("resource", gpu.resource());
        model.put("count", pod.getGpus());
        model.put("nodeSelector", gpu.nodeSelector());
        model.put("tolerations", gpu.tolerations());
        return model;
    }

    /**
     * A distributed TensorFlow, PyTorch, XGBoost or MXNet training (ADR 0048): sets the
     * {@code distributed} model ({@link DistributedTrainingMode}) then creates the {@code run.sh} ConfigMap —
     * NOTHING else before the Job: neither ServiceAccount, nor RoleBinding, nor Kubeflow CRD (ADR 0018).
     */
    static void createDistributedResources(KubernetesClient kubernetesClient, FreemarkerRenderer freemarkerRenderer,
                                           Map<String, Object> root, String namespace,
                                           Map<String, InstanceType> instanceTypes, String template) {
        Job job = (Job) root.get("job");
        Map<String, Object> distributed = DistributedTrainingMode.model(job.getOptions(), (String) root.get(KEY), namespace, instanceTypes);
        if (distributed != null && root.get(GPU_MODEL) instanceof Map<?, ?> gpu && gpu.get("count") instanceof Integer cards) {
            // torchrun: one process per card of the pod (F4.3).
            distributed.put("nproc", Math.max(1, cards));
        }
        root.put(DistributedTrainingMode.MODEL, distributed);
        ConfigMap runSh = kubernetesClient.configMaps().inNamespace(namespace)
                .load(freemarkerRenderer.renderFromTemplate(template, root))
                .item();
        kubernetesClient.configMaps().inNamespace(namespace).resource(runSh).create();
    }

    private Mono<List<ResolvedLibrary>> resolveLibraries(Tenant tenant, Job job) {
        List<Library> libraries = job.getLibraries();
        if (libraries == null) {
            libraries = new ArrayList<>();
        }

        if (job.getOptions() instanceof SparkOptions options) {
            libraries.add(options.getMainLibrary());
            if (options.getPyFiles() != null) {
                libraries.addAll(options.getPyFiles());
            }
        } else if (job.getOptions() instanceof FlinkOptions options) {
            libraries.add(options.getMainLibrary());
        } else if (job.getOptions() instanceof KnimeOptions options) {
            libraries.add(options.getArchive());
        } else if (job.getOptions() instanceof JvmOptions options && options.getMainLibrary() != null) {
            libraries.add(options.getMainLibrary());
        } else if (job.getOptions() instanceof SASOptions options && options.getArchive() != null) {
            libraries.add(options.getArchive());
        }

        Mono<List<ResolvedLibrary>> resolvedLibraries = Mono.just(new ArrayList<>());
        if (!CollectionUtils.isEmpty(libraries)) {
            resolvedLibraries = Flux.fromStream(libraries.stream())
                    .flatMap(e -> {
                        if (e instanceof FileLibrary library) {
                            // A library absent from storage stops the launch, explicitly: since
                            // S3BlobStorageClient returns an EMPTY result for an absent key (not an exception), a
                            // missing switchIfEmpty here would start the job WITHOUT its library.
                            return this.libraryManagerInputPort.findMetadataForId(tenant, library.getKey())
                                    .switchIfEmpty(Mono.error(() -> graal.systems.system.StandardErrorCodes.LIBRARY_NOT_FOUND
                                            .wrapAsException(library.getKey())))
                                    .map(r -> {
                                        ResolvedLibrary resolvedLibrary = new ResolvedLibrary();
                                        resolvedLibrary.setLibrary(e);
                                        resolvedLibrary.setName(r.getFilename());
                                        resolvedLibrary.setStorageKey(r.getKey());
                                        return resolvedLibrary;
                                    });

                            // TODO
                        } else if (e.equals(MavenLibrary.class)) {
                            return Mono.just(new ResolvedLibrary());
                        } else if (e.equals(PyPiLibrary.class)) {
                            return Mono.just(new ResolvedLibrary());
                        } else if (e.equals(CranLibrary.class)) {
                            return Mono.just(new ResolvedLibrary());
                        }
                        return Mono.just(new ResolvedLibrary());
                    })
                    .collectList();
        }
        return resolvedLibraries;
    }

    private Mono<Void> preRun(Tenant tenant, Job job, JobRun jobRun, WithTargetAndMetadata withTargetAndMetadata, Identity identity, Map<String, InstanceType> instanceTypes, KubernetesTarget target, String key, List<ResolvedLibrary> t2, KubernetesClient kubernetesClient, String namespace, Map<String, Object> root) {
        if (job.getOptions() instanceof BashOptions) {
            preBash(kubernetesClient, tenant, namespace, root, target);
        }
        if (job.getOptions() instanceof SASOptions) {
            preSAS(kubernetesClient, tenant, job, jobRun, t2, key, namespace, root);
        } else if (job.getOptions() instanceof SparkOptions options) {
            preSpark(kubernetesClient, tenant, target, job, jobRun, withTargetAndMetadata, identity, namespace, t2, root, key, instanceTypes);
        } else if (job.getOptions() instanceof FlinkOptions options) {
            if (job.getOptions().isGpu()) {
                throw new RuntimeException("GPU unavailable for the Flink runtime");
            } else {
                preFlink(kubernetesClient, job, namespace, t2, root, instanceTypes);
            }
        } else if (job.getOptions() instanceof KnimeOptions options) {
            if (job.getOptions().isGpu()) {
                throw new RuntimeException("GPU unavailable for the KNIME runtime");
            } else {
                preKnime(kubernetesClient, tenant, job, jobRun, identity, namespace, t2, key, root, target);
            }
        } else if (job.getOptions() instanceof PythonOptions) {
            if (job.getOptions().isGpu()) {
                throw new RuntimeException("GPU unavailable for the Python runtime");
            } else {
                prePython(kubernetesClient, tenant, namespace, root, target);
            }
        } else if (job.getOptions() instanceof DaskOptions) {
            preDask(kubernetesClient, tenant, namespace, root, target, instanceTypes);
        } else if (job.getOptions() instanceof DatabaseMigrationOptions) {
            return preDatabaseMigration(kubernetesClient, tenant, namespace, root, target, job);
        } else if (job.getOptions() instanceof TensorflowOptions) {
            createDistributedResources(kubernetesClient, this.freemarkerRenderer, root, namespace, instanceTypes, "tensorflow.run.sh.yaml.ftl");
        } else if (job.getOptions() instanceof MxnetOptions) {
            if (job.getOptions().isGpu()) {
                throw new RuntimeException("GPU unavailable for the MXNET runtime");
            } else {
                createDistributedResources(kubernetesClient, this.freemarkerRenderer, root, namespace, instanceTypes, "mxnet.run.sh.yaml.ftl");
            }
        } else if (job.getOptions() instanceof PytorchOptions) {
            createDistributedResources(kubernetesClient, this.freemarkerRenderer, root, namespace, instanceTypes, "pytorch.run.sh.yaml.ftl");
        } else if (job.getOptions() instanceof XgboostOptions) {
            createDistributedResources(kubernetesClient, this.freemarkerRenderer, root, namespace, instanceTypes, "xgboost.run.sh.yaml.ftl");
        } else if (job.getOptions() instanceof DbtOptions) {
            if (job.getOptions().isGpu()) {
                throw new RuntimeException("GPU unavailable for the DBT runtime");
            } else {
                preDbt(kubernetesClient, tenant, job, key, namespace, root, target, instanceTypes);
            }
        } else if (job.getOptions() instanceof RayOptions) {
            if (job.getOptions().isGpu()) {
                throw new RuntimeException("GPU unavailable for the Ray runtime");
            } else {
                preRay(kubernetesClient, tenant, namespace, root, target, instanceTypes);
            }
        } else if (job.getOptions() instanceof AirflowOptions) {
            if (job.getOptions().isGpu()) {
                throw new RuntimeException("GPU unavailable for the Airflow runtime");
            } else {
                preAirflow(kubernetesClient, tenant, namespace, root, target);
            }
        } else if (job.getOptions() instanceof graal.systems.system.HadoopAssessOptions) {
            createRunShConfigMap(kubernetesClient, this.freemarkerRenderer, root, namespace, "hadoop-assess.run.sh.yaml.ftl");
        } else if (job.getOptions() instanceof graal.systems.system.DltOptions) {
            if (job.getOptions().isGpu()) {
                throw new RuntimeException("GPU unavailable for the dlt runtime");
            }
            preDlt(kubernetesClient, tenant, job, jobRun, key, namespace, root, instanceTypes);
        } else if (job.getOptions() instanceof graal.systems.system.DbmateOptions) {
            if (job.getOptions().isGpu()) {
                throw new RuntimeException("GPU unavailable for the dbmate runtime");
            }
            preDbmate(kubernetesClient, tenant, job, key, namespace, root, instanceTypes);
        } else if (job.getOptions() instanceof LowCodeOptions) {
            preLowCode(kubernetesClient, tenant, target, job, jobRun, withTargetAndMetadata, identity, namespace, root, key, instanceTypes);
        } else if (job.getOptions() instanceof graal.systems.system.NotebookOptions notebook) {
            if (job.getOptions().isGpu()) {
                throw new RuntimeException("GPU unavailable for the notebook runtime");
            }
            preNotebook(kubernetesClient, namespace, root, notebook);
        } else if (job.getOptions() instanceof DockerOptions) {
            if (job.getOptions().isGpu()) {
                throw new RuntimeException("GPU unavailable for custom Docker applications");
            } else {
                return preDocker(kubernetesClient, tenant, namespace, root, key, target, job, jobRun);
            }
        } else if (job.getOptions() instanceof JvmOptions || job.getOptions() instanceof HiveOptions
                || job.getOptions() instanceof SqoopOptions || job.getOptions() instanceof graal.systems.system.HdfsCopyOptions
                || job.getOptions() instanceof graal.systems.system.IcebergMigrationOptions
                || job.getOptions() instanceof graal.systems.system.CompareOptions
                || job.getOptions() instanceof graal.systems.system.KafkaMirrorOptions) {
            preJvmFamily(kubernetesClient, job, namespace, t2, root, instanceTypes, key);
        } else if (job.getOptions() instanceof RuntimeOptions) {
            return preRuntimeBuild(kubernetesClient, tenant, jobRun, withTargetAndMetadata, namespace, root, key);
        }
        return Mono.empty();
    }

    /**
     * ADR 0097: a tenant runtime image build run. The model is recomputed
     * ({@link RuntimeBuildRun#model}), the run's egress limited to the registry and the platform index,
     * the push credential (the TENANT's sealed secret) placed in the run's Secret under
     * {@value RuntimeBuildRun#AUTH_KEY} — mounted in the push container only — and the scripts in the
     * run's ConfigMap. Never to a cluster the tenant controls.
     */
    private Mono<Void> preRuntimeBuild(KubernetesClient kubernetesClient, Tenant tenant, JobRun jobRun, WithTargetAndMetadata withTargetAndMetadata,
                                       String namespace, Map<String, Object> root, String key) {
        if (graal.systems.system.UntrustedClusters.isUntrusted(withTargetAndMetadata)) {
            return Mono.error(StandardErrorCodes.INFRASTRUCTURE_NOT_TRUSTED.wrapAsException(withTargetAndMetadata.getId(), "the registry credentials of a runtime build"));
        }
        if (this.registryPullSecret == null) {
            return Mono.error(new FeatureDisabledException(RuntimeOptions.BUILD_FEATURE));
        }
        Map<String, Object> model;
        try {
            model = RuntimeBuildRun.model(tenant, jobRun, RuntimeBuildRun.Settings.of(this.runtimeBuildPipIndexUrl, this.runtimeBuildBases,
                    this.runtimeBuildPlatform, this.runtimeBuildLayerSizeLimit, this.runtimeBuildInsecureRegistries), this.runtimeImageResolver);
        } catch (RuntimeException refused) {
            return Mono.error(refused);
        }
        String secretId = graal.systems.system.RuntimeBuilds.secretId(tenant).orElse(null);
        if (secretId == null) {
            return Mono.error(new FeatureDisabledException(RuntimeOptions.BUILD_FEATURE));
        }
        root.put(RuntimeBuildRun.MODEL, model);
        // The run's egress: the registry (push, and base) and the pip index, nothing else (ADR 0019 / 0083 §2).
        Set<String> destinations = RuntimeBuildRun.destinations(model);
        if (this.runNetworkPolicies.isCilium()) {
            List<String> fqdns = new ArrayList<>(RunNetworkPolicies.fqdnsOf(root));
            RuntimeBuildRun.fqdns(destinations).stream().filter(f -> !fqdns.contains(f)).forEach(fqdns::add);
            root.put(RunNetworkPolicies.EXTRA_FQDNS, fqdns);
        } else {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> egress = root.get(RunNetworkPolicies.EXTRA_EGRESS) instanceof List<?> l
                    ? new ArrayList<>((List<Map<String, Object>>) l) : new ArrayList<>();
            egress.addAll(LowCodeEgress.resolve(destinations));
            root.put(RunNetworkPolicies.EXTRA_EGRESS, egress);
        }
        return this.registryPullSecret.pushAuth(tenant, secretId, String.valueOf(model.get("target")))
                .publishOn(Schedulers.boundedElastic())
                .doOnNext(auth -> {
                    Map<String, String> always = new LinkedHashMap<>();
                    if (root.get(RUN_SECRET_ALWAYS) instanceof Map<?, ?> existing) {
                        existing.forEach((k, v) -> always.put(String.valueOf(k), String.valueOf(v)));
                    }
                    always.put(RuntimeBuildRun.AUTH_KEY, RegistryPullSecret.dockerConfigJson(auth));
                    root.put(RUN_SECRET_ALWAYS, always);
                    root.put("runCredentialsSecret", runCredentialsSecretName(key));
                    ConfigMap scripts = kubernetesClient.configMaps().inNamespace(namespace)
                            .load(this.freemarkerRenderer.renderFromTemplate("runtime-build.scripts.yaml.ftl", root))
                            .item();
                    kubernetesClient.configMaps().resource(scripts).create();
                    log.info("Build {}: {} package(s) on {} → {}", jobRun.getId(), model.get("requirementCount"), model.get("baseImage"), model.get("target"));
                })
                .then();
    }

    /**
     * The ServiceAccount of workloads — <strong>supplied by the platform</strong>, never
     * built here anymore.
     *
     * <h2>What this method used to do, and why it was a guaranteed 403</h2>
     * <p>It created, <strong>for each job</strong>:</p>
     * <ol>
     *   <li>a {@code Secret} of type {@code kubernetes.io/dockerconfigjson} in the execution
     *       namespace. Yet {@code graal-run} <strong>must receive no Secret</strong>:
     *       that is the decision that protects against user code going to read the neighbor's keys.
     *       The runtime images live in the <strong>public</strong> Harbor project
     *       {@code graal-runtime} and are pulled anonymously — the pull secret has no purpose anymore;</li>
     *   <li>a {@code ServiceAccount} {@code <jobId>-sa}, which the {@code graal-scheduler} Role
     *       forbids creating;</li>
     *   <li>a {@code RoleBinding} of that account to the ClusterRole <strong>{@code edit}</strong>.
     *       That is: every user job pod could modify the whole namespace. Even
     *       if the creation had been allowed, it was the flaw not to carry into production.</li>
     * </ol>
     *
     * <p>The account now comes from {@code graal.run.service-account} ({@code GRAAL_RUNNER_SERVICE_ACCOUNT},
     * default {@code graal-runner}), and the template does not even mount its token
     * ({@code automountServiceAccountToken: false}): a user job has nothing to ask of
     * the apiserver.</p>
     */
    private void prepareServiceAccount(Map<String, Object> root) {
        root.put("runnerServiceAccount", this.runnerServiceAccount);
    }

    protected Mono<Map<String, Object>> enrichWithInitContainers(Tenant tenant, Job job, JobRun jobRun, Map<String, Object> root, List<ResolvedLibrary> libraries) {
        if (!CollectionUtils.isEmpty(libraries)) {

            String toolboxImage = root.get("toolboxImage") != null ? (String) root.get("toolboxImage") : this.runtimeImageResolver.toolbox();
            List<Container> containers = getInitContainers(tenant, libraries, toolboxImage, (String) root.get("runCredentialsSecret"),
                    Boolean.TRUE.equals(root.get(RUN_STORAGE_SESSION)));
            if (!CollectionUtils.isEmpty(containers)) {
                try {
                    YAMLMapper yamlMapper = new YAMLMapper();
                    yamlMapper = yamlMapper.rebuild()
                            .disable(YAMLWriteFeature.WRITE_DOC_START_MARKER)
                            .enable(YAMLWriteFeature.LITERAL_BLOCK_STYLE)
                            .build();
                    root.put("initContainers", yamlMapper.writeValueAsString(containers));
                } catch (JacksonException jsonProcessingException) {
                    throw new RuntimeException(jsonProcessingException);
                }
            }
            return Mono.just(root);
        }
        return Mono.just(root);
    }

    private void postSpark(KubernetesClient kubernetesClient, Tenant tenant, Job job, JobRun jobRun, String
            namespace, Map<String, Object> root, String key) {
        String featureIngress = job.getMetadata().any().getOrDefault(Features.FEATURES_BETA_INGRESS, "false").toString();
        log.info("Prepare Ingress: {}", featureIngress);
//        if (BooleanUtils.toBoolean(featureIngress)) {
//            // ingress
//            io.fabric8.kubernetes.api.model.Service service = kubernetesClient.services()
//                    .inNamespace(namespace)
//                    .list()
//                    .getItems()
//                    .stream()
//                    .filter(e -> e.getSpec().getSelector().containsKey(KubernetesUtils.JOB_ID) && e.getSpec().getSelector().containsKey(KubernetesUtils.RUN_ID))
//                    .filter(e -> job.getId().equals(e.getSpec().getSelector().get(KubernetesUtils.JOB_ID)) && run.getId().equals(e.getSpec().getSelector().get(KubernetesUtils.RUN_ID)))
//                    .findFirst()
//                    .orElseThrow(() -> new RuntimeException("Can not find service for job id " + job.getId() + " and run id " + run.getId())); // TODO filter at client level
//            log.info("Create Ingress for Service: {} on ports ", service.getMetadata().getName(), service.getSpec().getPorts());
//
//            root.put("serviceName", service.getMetadata().getName());
//            root.put("servicePort", service.getSpec().getPorts().get(0).getPort());
//            Ingress ingress = kubernetesClient.extensions().ingresses().inNamespace(namespace)
//                    .load(this.freemarkerRenderer.render("spark.ingress.yaml.ftl", root))
//                    .item();
//            run.getMetadata().set("spark.ui", "https://" + target.getIngress().getHostname() + "/data-spark/jobs/" + key);
//
//            kubernetesClient.extensions().ingresses().create(ingress);
//        }
    }

    /**
     * NOTEBOOK job (ADR 0042 §4): the {@code run.sh} ConfigMap only, like a python job. The user's
     * values are passed to the template already ENCODED ({@link #notebookModel}): the inline notebook and the
     * parameters in base64, the rest between single quotes (`shq`).
     */
    private void preNotebook(KubernetesClient kubernetesClient, String namespace, Map<String, Object> root,
                             graal.systems.system.NotebookOptions notebook) {
        root.putAll(notebookModel(notebook));
        ConfigMap runSh = kubernetesClient.configMaps().inNamespace(namespace)
                .load(this.freemarkerRenderer.renderFromTemplate("notebook.run.sh.yaml.ftl", root))
                .item();
        kubernetesClient.configMaps().resource(runSh).create();
    }

    /** The model of the {@code notebook.run.sh.ftl} template; public for {@code TemplateModels}. */
    public static Map<String, Object> notebookModel(graal.systems.system.NotebookOptions notebook) {
        // The computation lives in the model (NotebookRunModel): the edge path (ADR 0085) renders the same run.sh.
        return graal.systems.system.NotebookRunModel.of(notebook);
    }

    private void prePython(KubernetesClient kubernetesClient, Tenant tenant, String
            namespace, Map<String, Object> root, KubernetesTarget target) {
        // run.sh — that of the probe for a connection test (ADR 0071, addendum of 2026-11-04).
        String template = root.get(graal.systems.system.ConnectionTestRuns.MODEL) != null
                ? "connection-probe.run.sh.yaml.ftl" : "python.run.sh.yaml.ftl";
        ConfigMap runSh = kubernetesClient.configMaps().inNamespace(namespace)
                .load(this.freemarkerRenderer.renderFromTemplate(template, root))
                .item();
        kubernetesClient.configMaps().resource(runSh).create();
    }

    private void preKnime(KubernetesClient kubernetesClient, Tenant tenant, Job job, JobRun jobRun, Identity identity, String namespace, List<ResolvedLibrary> libraries, String key, Map<String, Object> root, KubernetesTarget target) {

        root.put("archive", libraries.stream().filter(l -> l.getLibrary().equals(((KnimeOptions) job.getOptions()).getArchive())).findFirst().orElseThrow());
        root.put("libraries", libraries.stream().filter(l -> !l.getLibrary().equals(((KnimeOptions) job.getOptions()).getArchive())).collect(Collectors.toList()));

        // run.sh
        ConfigMap runSh = kubernetesClient.configMaps().inNamespace(namespace)
                .load(this.freemarkerRenderer.renderFromTemplate("knime.run.sh.yaml.ftl", root))
                .item();
        kubernetesClient.configMaps().resource(runSh).create();
    }

    /**
     * LOCAL Flink (ADR 0044): {@code flink run -t local}, a mini-cluster in the Job's pod, a single
     * ConfigMap ({@code run.sh}). No more {@code run-application --target kubernetes-application} nor
     * JobManager/TaskManager pod template ConfigMap: that mode created its pods through the apiserver,
     * with a ServiceAccount and a kubeconfig per job (rule 8, ADR 0018).
     */
    private void preFlink(KubernetesClient kubernetesClient, Job job, String namespace, List<ResolvedLibrary> libraries,
                          Map<String, Object> root, Map<String, InstanceType> instanceTypes) {
        // STANDALONE cluster (number_task_managers ≥ 1): JobManager and TaskManagers on the job's image.
        FlinkClusterSpec.of(job.getOptions()).ifPresent(spec -> root.put(RunFlinkCluster.MODEL, RunFlinkCluster.model(
                (String) root.get(KEY), spec, instanceTypes, ((FlinkOptions) job.getOptions()).getConf(),
                this.runtimeImageResolver.resolve(job))));
        createFlinkLocalResources(kubernetesClient, this.freemarkerRenderer, root, namespace, instanceTypes, job, libraries);
    }

    /**
     * Lot L04 (2026-10-10): the JVM, stream and Hadoop types of register §0. One pod, one
     * {@code run.sh} ConfigMap ({@link JvmRuntimeMode}) — and, for Beam on FlinkRunner, the ConfigMap of the run's
     * Flink cluster ({@link RunFlinkCluster}), whose Deployments follow the Job.
     */
    private void preJvmFamily(KubernetesClient kubernetesClient, Job job, String namespace, List<ResolvedLibrary> libraries,
                              Map<String, Object> root, Map<String, InstanceType> instanceTypes, String key) {
        if (job.getOptions() instanceof BeamOptions beam) {
            // §3.22: JobManager on `flink`; TaskManagers on `flink-beam` (Python SDK harness) for a Python
            // pipeline, on `flink` for a Java pipeline. A missing image: 501 runtime-image/<name>.
            FlinkClusterSpec.of(beam).ifPresent(spec -> root.put(RunFlinkCluster.MODEL, beam.usesPython()
                    ? RunFlinkCluster.pythonModel(key, spec, instanceTypes,
                            this.runtimeImageResolver.require(RuntimeImageResolver.FLINK),
                            this.runtimeImageResolver.require(RuntimeImageResolver.FLINK_BEAM))
                    : RunFlinkCluster.model(key, spec, instanceTypes, Map.of(),
                            this.runtimeImageResolver.require(RuntimeImageResolver.FLINK))));
        }
        if (job.getOptions() instanceof HiveOptions || job.getOptions() instanceof SqoopOptions) {
            // ADR 0105, lot H7: hive (spark-sql) and the Sqoop facade on the run's standalone Spark cluster.
            prepareSparkDistributed(job, instanceTypes, key, namespace, root);
        }
        createJvmFamilyResources(kubernetesClient, this.freemarkerRenderer, root, namespace, instanceTypes, job, libraries);
    }

    /** The {@code run.sh} template of each type of the JVM family ({@link JvmRuntimeMode}). */
    static String jvmFamilyTemplate(Options options) {
        if (options instanceof ApacheHadoopOptions || options instanceof MapReduceOptions) {
            return "hadoop.jar.run.sh.yaml.ftl";
        } else if (options instanceof PulsarJobOptions) {
            return "pulsar.run.sh.yaml.ftl";
        } else if (options instanceof SqoopOptions) {
            return "sqoop.run.sh.yaml.ftl";
        } else if (options instanceof HiveOptions) {
            return "hive.run.sh.yaml.ftl";
        } else if (options instanceof graal.systems.system.HdfsCopyOptions) {
            return "hdfs-copy.run.sh.yaml.ftl";
        } else if (options instanceof graal.systems.system.IcebergMigrationOptions) {
            return "iceberg-migration.run.sh.yaml.ftl";
        } else if (options instanceof graal.systems.system.CompareOptions) {
            return "compare.run.sh.yaml.ftl";
        } else if (options instanceof graal.systems.system.KafkaMirrorOptions) {
            return "kafka-mirror.run.sh.yaml.ftl";
        } else if (options instanceof BeamOptions beam && beam.usesPython()) {
            // §3.22: the Beam Python driver (DirectRunner, or FlinkRunner through the preloaded job server).
            return "beam-python.run.sh.yaml.ftl";
        }
        return "jvm.run.sh.yaml.ftl";
    }

    /** Static so that {@code JvmFamilyRunObjectsTest} replays it against a simulated apiserver. */
    static void createJvmFamilyResources(KubernetesClient kubernetesClient, FreemarkerRenderer freemarkerRenderer,
                                         Map<String, Object> root, String namespace, Map<String, InstanceType> instanceTypes,
                                         Job job, List<ResolvedLibrary> libraries) {
        if (job.getOptions() instanceof BeamOptions beam && beam.usesPython()) {
            // Beam Python: no main jar; the pipeline file is a library of the job (/workspace).
            root.put("libraries", libraries);
        } else if (job.getOptions() instanceof JvmOptions jvm) {
            Object mainLibrary = jvm.getMainLibrary();
            root.put("main_file", libraries.stream().filter(l -> java.util.Objects.equals(l.getLibrary(), mainLibrary)).findFirst()
                    .orElseThrow(() -> StandardErrorCodes.MISSING_PARAMETER.wrapAsException("main_library")));
            root.put("libraries", libraries.stream().filter(l -> !java.util.Objects.equals(l.getLibrary(), mainLibrary)).collect(Collectors.toList()));
        } else {
            root.put("libraries", libraries);
        }
        try {
            root.put(JvmRuntimeMode.MODEL, JvmRuntimeMode.model((String) root.get(KEY), job.getOptions(), instanceTypes));
        } catch (IllegalArgumentException e) {
            throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException(e.getMessage());
        }
        if (root.get(RunFlinkCluster.MODEL) != null) {
            RunFlinkCluster.createConfig(kubernetesClient, freemarkerRenderer, root, namespace);
        }
        ConfigMap runSh = kubernetesClient.configMaps().inNamespace(namespace)
                .load(freemarkerRenderer.renderFromTemplate(jvmFamilyTemplate(job.getOptions()), root))
                .item();
        kubernetesClient.configMaps().inNamespace(namespace).resource(runSh).create();
    }

    /** Static so that {@code LocalRuntimeRunObjectsTest} replays it against a simulated apiserver. */
    static void createFlinkLocalResources(KubernetesClient kubernetesClient, FreemarkerRenderer freemarkerRenderer,
                                          Map<String, Object> root, String namespace, Map<String, InstanceType> instanceTypes,
                                          Job job, List<ResolvedLibrary> libraries) {
        Object mainLibrary = ((FlinkOptions) job.getOptions()).getMainLibrary();
        root.put("main_file", libraries.stream().filter(l -> java.util.Objects.equals(l.getLibrary(), mainLibrary)).findFirst()
                .orElseThrow(() -> StandardErrorCodes.MISSING_PARAMETER.wrapAsException("main_library")));
        root.put("libraries", libraries.stream().filter(l -> !java.util.Objects.equals(l.getLibrary(), mainLibrary)).collect(Collectors.toList()));
        if (root.get(RunFlinkCluster.MODEL) != null) {
            // In a standalone cluster, a jar placed in THIS pod is not on the TaskManagers (-C requires the
            // same path everywhere): a single jar, the main one, which the client sends to the JobManager.
            boolean extraJars = libraries.stream().anyMatch(l -> !java.util.Objects.equals(l.getLibrary(), mainLibrary)
                    && l.getName() != null && l.getName().endsWith(".jar"));
            if (extraJars) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("Flink in standalone cluster: a single jar"
                        + " (main_library, with its dependencies); the job's .jar libraries would not be on the TaskManagers");
            }
            RunFlinkCluster.createConfig(kubernetesClient, freemarkerRenderer, root, namespace);
        }
        createLocalRuntimeResources(kubernetesClient, freemarkerRenderer, root, namespace, instanceTypes, "flink.run.sh.yaml.ftl");
    }

    private Mono<Void> preDatabaseMigration(KubernetesClient kubernetesClient, Tenant tenant, String
            namespace, Map<String, Object> root, KubernetesTarget target, Job job) {

        DatabaseMigrationOptions databaseMigrationOptions = (DatabaseMigrationOptions) job.getOptions();
        databaseMigrationOptions.setDockerImage(this.runtimeImageResolver.require(RuntimeImageResolver.LIQUIBASE));
        return this.dataWarehouseManagerInputPort.findDataWarehouseById(tenant, databaseMigrationOptions.getDataWarehouseId())
                .flatMap(dataWarehouse -> Mono.zip(
                                targetDatabaseAccount(tenant, dataWarehouse, job),
                                this.dataWarehouseManagerInputPort.findChangesForDataWarehouse(tenant, dataWarehouse, PageRequest.of(0, 2000))
                        )
                        .map(t2 -> {

                            DataWarehouse account = t2.getT1().dataWarehouse();
//                            List<Change> changes = t2.getT2().getContent();
//                            root.put("changes", changes);

                            String driver = JdbcUtils.getDriver(account);
                            String url = JdbcUtils.getUrl(account, tenant, this.sharedPublicUrlsUtils);

                            root.put("dataWarehouse", account);
                            root.put("driver", driver);
                            root.put("url", url);
                            // The password of the target database, and that of the git repository, go through the run's
                            // Secret (ADR 0025), read by secretKeyRef in the main container — NEVER in a
                            // ConfigMap: liquibase.properties and run.sh carried the value in clear, and these
                            // ConfigMaps remain in graal-run after the run (2026-10-02).
                            if (root.get("runCredentialsSecret") == null) {
                                throw StandardErrorCodes.MISSING_PARAMETER.wrapAsException("identity_id");
                            }
                            Map<String, String> extra = new LinkedHashMap<>();
                            extra.put(RUN_CREDENTIALS_DATABASE_PASSWORD, t2.getT1().password());
                            if (databaseMigrationOptions.getRepository() != null
                                    && StringUtils.isNotBlank(databaseMigrationOptions.getRepository().getPassword())) {
                                extra.put(RUN_CREDENTIALS_GIT_PASSWORD, databaseMigrationOptions.getRepository().getPassword());
                            }
                            root.put(RUN_SECRET_EXTRA, extra);

                            // liquibase.properties
                            ConfigMap liquibaseProperties = kubernetesClient.configMaps().inNamespace(namespace)
                                    .load(this.freemarkerRenderer.renderFromTemplate("database-migration.configuration.yaml.ftl", root))
                                    .item();
                            kubernetesClient.configMaps().resource(liquibaseProperties).create();

                            // run.sh
                            ConfigMap runSh = kubernetesClient.configMaps().inNamespace(namespace)
                                    .load(this.freemarkerRenderer.renderFromTemplate("database-migration.run.sh.yaml.ftl", root))
                                    .item();
                            kubernetesClient.configMaps().resource(runSh).create();

                            return root;
                        }))
                .then();
    }

    /**
     * The account that Liquibase opens: the warehouse as the template reads it (its {@code username}) and the password in
     * clear.
     */
    record TargetDatabaseAccount(DataWarehouse dataWarehouse, String password) {
        @Override
        public String toString() {
            return "TargetDatabaseAccount[" + dataWarehouse.getId() + ", " + dataWarehouse.getUsername() + "]";
        }
    }

    /**
     * The account of a migration's target database. MANAGED database (ADR 0100, addendum of 2026-11-12): the
     * MIGRATION account {@code graal_migrate} (write, not superuser) — never the warehouse's {@code graal_ro},
     * which cannot create anything — handed over only if the job's IDENTITY has {@code /datawarehouse/edit} on
     * the warehouse ({@code internalMigrationPassword}). EXTERNAL database: its account and secret, under the
     * launcher's permission, as before.
     */
    Mono<TargetDatabaseAccount> targetDatabaseAccount(Tenant tenant, DataWarehouse dataWarehouse, Job job) {
        if ("managed".equals(dataWarehouse.getType()) && KubernetesManagedDatabaseSchedulerAdapter.engineOf(dataWarehouse) != null) {
            return this.dataWarehouseManagerInputPort.internalMigrationPassword(tenant, dataWarehouse, job.getIdentityId())
                    .map(password -> {
                        DataWarehouse migration = new DataWarehouse();
                        org.springframework.beans.BeanUtils.copyProperties(dataWarehouse, migration);
                        migration.setUsername(graal.systems.system.adapter.ManagedDatabaseSchedulerAdapter.MIGRATION_USER);
                        migration.setPassword(null);
                        return new TargetDatabaseAccount(migration, password);
                    });
        }
        return this.secretManagerInputPort.findSecretById(tenant, dataWarehouse.getPassword())
                .map(secret -> new TargetDatabaseAccount(dataWarehouse,
                        new String(Base64.getDecoder().decode(secret.getData()), StandardCharsets.UTF_8)));
    }

    /**
     * LOCAL Dask (D1, v1.1; {@link LocalRuntimeMode}): a {@code LocalCluster} in the Job's pod,
     * a single ConfigMap ({@code run.sh}). No more {@code KubeCluster} nor {@code kubernetes.yaml}
     * ConfigMap: its worker pods required a ServiceAccount and a token (rule 8).
     */
    private void preDask(KubernetesClient kubernetesClient, Tenant tenant, String
            namespace, Map<String, Object> root, KubernetesTarget target, Map<String, InstanceType> instanceTypes) {
        createLocalRuntimeResources(kubernetesClient, this.freemarkerRenderer, root, namespace, instanceTypes, "dask.run.sh.yaml.ftl");
    }

    /**
     * dbt, Dask, Ray and Flink in local mode: sets the {@code localRuntime} model ({@link LocalRuntimeMode}),
     * then creates the {@code run.sh} ConfigMap — NOTHING else: neither ServiceAccount, nor RoleBinding, nor CRD,
     * nor any Secret other than the run's (rules 8 and 9). Static so that {@code LocalRuntimeRunObjectsTest}
     * replays it against a simulated apiserver that refuses any other object.
     */
    static void createLocalRuntimeResources(KubernetesClient kubernetesClient, FreemarkerRenderer freemarkerRenderer,
                                            Map<String, Object> root, String namespace,
                                            Map<String, InstanceType> instanceTypes, String template) {
        Job job = (Job) root.get("job");
        root.put("localRuntime", LocalRuntimeMode.model(job.getOptions(), instanceTypes));
        ConfigMap runSh = kubernetesClient.configMaps().inNamespace(namespace)
                .load(freemarkerRenderer.renderFromTemplate(template, root))
                .item();
        kubernetesClient.configMaps().inNamespace(namespace).resource(runSh).create();
    }

    /** LOCAL dbt (D1, v1.1): the sequence of commands of {@link graal.systems.system.DbtCommands}, one ConfigMap. */
    private void preDbt(KubernetesClient kubernetesClient, Tenant tenant, Job job, String key, String
            namespace, Map<String, Object> root, KubernetesTarget target, Map<String, InstanceType> instanceTypes) {
        // ADR 0118: project pulled from a git repository, cloned by the platform's init container (dlt image, which carries git).
        if (job.getOptions() instanceof DbtOptions dbt && dbt.getRepository() != null) {
            String gitImage = this.runtimeImageResolver.require(RuntimeImageResolver.DLT);
            boolean password = putGitPassword(tenant, job, key, root);
            root.put(GitCloneModel.MODEL, GitCloneModel.model(dbt.getRepository(), password, gitImage));
        }
        createLocalRuntimeResources(kubernetesClient, this.freemarkerRenderer, root, namespace, instanceTypes, "dbt.run.sh.yaml.ftl");
    }

    /**
     * The job that {@link #preLowCode} hands to the templates in place of the low-code job: same fields,
     * options set afterwards according to the mode, and metadata saying {@code lowcode} and
     * {@code mode} — NOT the definition (fix/lowcode-definition, 2026-09-29: it ended up in the
     * init container command, readable with {@code kubectl get pod -o yaml}).
     */
    static Job lowCodeTranslation(Job job, LowCodeOptions options) {
        Job newJob = new Job();
        newJob.setName(job.getName());
        newJob.setCreated(job.getCreated());
        newJob.setId(job.getId());
        newJob.setIdentityId(job.getIdentityId());
        newJob.setProjectId(job.getProjectId());
        newJob.setLabels(job.getLabels());
        newJob.setUpdated(job.getUpdated());
        newJob.setDescription(job.getDescription());

        // fix/lowcode-definition (2026-09-29): the DEFINITION no longer enters the template model.
        // It was pasted into the command of the `low-code` init container (readable with `kubectl get
        // pod -o yaml` from graal-run, S3 keys included). The pod now only sends the reference of
        // its run to POST /code?download; the server re-reads the definition stored in the job.
        Metadata metadata = new Metadata();
        metadata.any().put("lowcode", true);
        metadata.any().put("mode", options.getMode());
        newJob.setMetadata(metadata);
        return newJob;
    }

    private void preLowCode(KubernetesClient kubernetesClient, Tenant tenant, KubernetesTarget target, Job job, JobRun jobRun, WithTargetAndMetadata withTargetAndMetadata, Identity identity, String namespace, Map<String, Object> root, String key, Map<String, InstanceType> instanceTypes) {

        LowCodeOptions options = (LowCodeOptions) job.getOptions();
        // The init container downloads the code under the job's identity (POST /code?download): without
        // it, it has nothing to authenticate with, and the template cannot render it.
        if (identity == null) {
            throw StandardErrorCodes.MISSING_PARAMETER.wrapAsException("identity_id");
        }

        Job newJob = lowCodeTranslation(job, options);

        root.put("job", newJob);
        // The low-code init container: 501 as long as GRAAL_RUNTIME_IMAGE_LOWCODE is not set.
        root.put("lowcodeImage", this.runtimeImageResolver.require(RuntimeImageResolver.LOWCODE));

        switch (options.getMode()) {
            case "pyspark":
                SparkOptions sparkOptions = new SparkOptions();
                sparkOptions.setDockerImage(this.runtimeImageResolver.require(RuntimeImageResolver.SPARK));
                sparkOptions.setInstanceType(options.getInstanceType());
                sparkOptions.setDriverInstanceType(options.getInstanceType());
                sparkOptions.setExecutorInstanceType(options.getExecutorInstanceType());
                sparkOptions.setNumberExecutors(options.getNumberExecutors());
                newJob.setOptions(sparkOptions);

                VirtualLibrary sparkLibrary = new VirtualLibrary();
                sparkOptions.setMainLibrary(sparkLibrary);
                ResolvedLibrary resolvedSparkLibrary = new ResolvedLibrary();
                resolvedSparkLibrary.setName("src/code.py");
                resolvedSparkLibrary.setLibrary(sparkLibrary);

                preSpark(kubernetesClient, tenant, target, newJob, jobRun, withTargetAndMetadata, identity, namespace, List.of(resolvedSparkLibrary), root, key, instanceTypes);
                break;
            case "pandas":
                PythonOptions pandasOptions = new PythonOptions();
                pandasOptions.setDockerImage(this.runtimeImageResolver.require(RuntimeImageResolver.PYTHON));
                pandasOptions.setInstanceType(options.getInstanceType());
                pandasOptions.setFile("src/code.py");
                newJob.setOptions(pandasOptions);

                prePython(kubernetesClient, tenant, namespace, root, target);
                break;
            case "polars":
            case "duckdb":
                // 2026-10-27: the exported code (src/code.py; duckdb: frozen launcher + pipeline.sql) follows the
                // path of python jobs, in the polars-duckdb image (httpfs preinstalled, no download).
                PythonOptions exportOptions = new PythonOptions();
                exportOptions.setDockerImage(this.runtimeImageResolver.require(RuntimeImageResolver.POLARS_DUCKDB));
                exportOptions.setInstanceType(options.getInstanceType());
                exportOptions.setFile("src/code.py");
                newJob.setOptions(exportOptions);

                prePython(kubernetesClient, tenant, namespace, root, target);
                break;
            case "flink":
                // Lot L04: FlinkPipeline.java compiled by the init containers (jars from the flink image, javac
                // from the spark image), then run in LOCAL Flink (one pod) — LowCodeLanguages.RUNNABLE_MODES.
                FlinkOptions flinkOptions = new FlinkOptions();
                flinkOptions.setDockerImage(this.runtimeImageResolver.require(RuntimeImageResolver.FLINK));
                flinkOptions.setInstanceType(options.getInstanceType());
                flinkOptions.setMainClassName("FlinkPipeline");
                newJob.setOptions(flinkOptions);
                root.put(LOWCODE_BUILD, lowCodeBuild("flink", this.runtimeImageResolver.require(RuntimeImageResolver.SPARK),
                        flinkOptions.getDockerImage()));

                VirtualLibrary flinkLibrary = new VirtualLibrary();
                flinkOptions.setMainLibrary(flinkLibrary);
                ResolvedLibrary resolvedFlinkLibrary = new ResolvedLibrary();
                resolvedFlinkLibrary.setName(LOWCODE_JAR);
                resolvedFlinkLibrary.setLibrary(flinkLibrary);

                preFlink(kubernetesClient, newJob, namespace, List.of(resolvedFlinkLibrary), root, instanceTypes);
                break;
            case "java":
                // Lot L04: SparkPipeline.java compiled by the javac of the spark image (init container), then
                // spark-submit --class SparkPipeline in local mode, like pyspark.
                SparkOptions javaOptions = new SparkOptions();
                javaOptions.setDockerImage(this.runtimeImageResolver.require(RuntimeImageResolver.SPARK));
                javaOptions.setInstanceType(options.getInstanceType());
                javaOptions.setDriverInstanceType(options.getInstanceType());
                javaOptions.setExecutorInstanceType(options.getExecutorInstanceType());
                javaOptions.setNumberExecutors(options.getNumberExecutors());
                javaOptions.setMainClassName("SparkPipeline");
                newJob.setOptions(javaOptions);
                root.put(LOWCODE_BUILD, lowCodeBuild("java", javaOptions.getDockerImage(), null));

                VirtualLibrary javaLibrary = new VirtualLibrary();
                javaOptions.setMainLibrary(javaLibrary);
                ResolvedLibrary resolvedJavaLibrary = new ResolvedLibrary();
                resolvedJavaLibrary.setName(LOWCODE_JAR);
                resolvedJavaLibrary.setLibrary(javaLibrary);

                preSpark(kubernetesClient, tenant, target, newJob, jobRun, withTargetAndMetadata, identity, namespace, List.of(resolvedJavaLibrary), root, key, instanceTypes);
                break;
            case "ray":
                RayOptions rayOptions = new RayOptions();
                rayOptions.setDockerImage(this.runtimeImageResolver.require(RuntimeImageResolver.RAY));
                rayOptions.setInstanceType(options.getInstanceType());
                rayOptions.setFile("src/code.py");
                newJob.setOptions(rayOptions);

                preRay(kubernetesClient, tenant, namespace, root, target, instanceTypes);
                break;
            case "beam":
            case "apache_beam":
                // Lot L04: the generated PYTHON Beam code (src/code.py), DirectRunner, in the beam-python image.
                // Before: a SparkRunner on a beam.jar that nothing built (debt 54).
                PythonOptions beamOptions = new PythonOptions();
                beamOptions.setDockerImage(this.runtimeImageResolver.require(RuntimeImageResolver.BEAM_PYTHON));
                beamOptions.setInstanceType(options.getInstanceType());
                beamOptions.setFile("src/code.py");
                newJob.setOptions(beamOptions);

                prePython(kubernetesClient, tenant, namespace, root, target);
                break;
            case "dask":
                DaskOptions daskOptions = new DaskOptions();
                daskOptions.setDockerImage(this.runtimeImageResolver.require(RuntimeImageResolver.DASK));
                daskOptions.setInstanceType(options.getInstanceType());
                daskOptions.setFile("src/code.py");
                daskOptions.setInstanceType(options.getInstanceType());
                daskOptions.setDriverInstanceType(options.getInstanceType());
                daskOptions.setWorkerInstanceType(options.getExecutorInstanceType());
                daskOptions.setNumberWorkers(options.getNumberExecutors());
                daskOptions.setNumberWorkersMax(options.getNumberExecutors());

                newJob.setOptions(daskOptions);

                preDask(kubernetesClient, tenant, namespace, root, target, instanceTypes);
                break;
            default:
                throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("mode", String.join(", ", LowCodeLanguages.RUNNABLE_MODES), options.getMode());
        }

    }

    /** The model of the low-code JVM compilation step ({@code low-code.yaml.ftl}, init container {@code low-code-build}). */
    static final String LOWCODE_BUILD = "lowcodeBuild";
    /** The jar that the compilation step produces, relative to {@code /workspace}. */
    static final String LOWCODE_JAR = "target/lowcode/pipeline.jar";

    /**
     * {@code mode} java or flink: the image that compiles (Spark's, the only one of runtime-images/ that
     * carries a JDK, 17) and, for Flink, the one whose jars form the compilation classpath.
     */
    static Map<String, Object> lowCodeBuild(String mode, String compilerImage, String flinkImage) {
        Map<String, Object> build = new LinkedHashMap<>();
        build.put("mode", mode);
        build.put("compilerImage", compilerImage);
        build.put("mainClass", "java".equals(mode) ? "SparkPipeline" : "FlinkPipeline");
        build.put("jar", LOWCODE_JAR);
        if (flinkImage != null) {
            build.put("flinkImage", flinkImage);
        }
        return build;
    }

    /** LOCAL Ray (D1, v1.1): a Ray head in the Job's pod ({@code ray start --head}), one ConfigMap. */
    private void preRay(KubernetesClient kubernetesClient, Tenant tenant, String
            namespace, Map<String, Object> root, KubernetesTarget target, Map<String, InstanceType> instanceTypes) {
        Job job = (Job) root.get("job");
        if (DistributedTraining.isDistributed(job.getOptions())) {
            // DISTRIBUTED Ray (number_workers >= 2): one indexed Job, head at index 0, workers at the others (ADR 0048).
            createDistributedResources(kubernetesClient, this.freemarkerRenderer, root, namespace, instanceTypes, "ray.run.sh.yaml.ftl");
            return;
        }
        createLocalRuntimeResources(kubernetesClient, this.freemarkerRenderer, root, namespace, instanceTypes, "ray.run.sh.yaml.ftl");
    }

    /** The {@code run.sh} ConfigMap of a template, the only resource before the Job (hadoop-assess). */
    static void createRunShConfigMap(KubernetesClient kubernetesClient, FreemarkerRenderer freemarkerRenderer,
                                     Map<String, Object> root, String namespace, String template) {
        ConfigMap runSh = kubernetesClient.configMaps().inNamespace(namespace)
                .load(freemarkerRenderer.renderFromTemplate(template, root))
                .item();
        kubernetesClient.configMaps().resource(runSh).create();
    }

    private void preAirflow(KubernetesClient kubernetesClient, Tenant tenant, String
            namespace, Map<String, Object> root, KubernetesTarget target) {
        // run.sh
        ConfigMap runSh = kubernetesClient.configMaps().inNamespace(namespace)
                .load(this.freemarkerRenderer.renderFromTemplate("airflow.run.sh.yaml.ftl", root))
                .item();
        kubernetesClient.configMaps().resource(runSh).create();
    }

    private void preBash(KubernetesClient kubernetesClient, Tenant tenant, String
            namespace, Map<String, Object> root, KubernetesTarget target) {

        // run.sh
        ConfigMap runSh = kubernetesClient.configMaps().inNamespace(namespace)
                .load(this.freemarkerRenderer.renderFromTemplate("bash.run.sh.yaml.ftl", root))
                .item();
        kubernetesClient.configMaps().resource(runSh).create();
    }

    private void preSAS(KubernetesClient kubernetesClient, Tenant tenant, Job job, JobRun jobRun, List<ResolvedLibrary> libraries,
                        String key, String namespace, Map<String, Object> root) {
        // SAS project: the git password (sealed in the job) is only opened here, for the run's Secret only
        // (GRAAL_GIT_PASSWORD, read by secretKeyRef) — never in the model, the spec or a ConfigMap.
        boolean password = putGitPassword(tenant, job, key, root);
        root.put(SasRunModel.MODEL, SasRunModel.model(job, jobRun, libraries, password));

        // run.sh (and program.sas, if the job carries lines)
        ConfigMap runSh = kubernetesClient.configMaps().inNamespace(namespace)
                .load(this.freemarkerRenderer.renderFromTemplate("sas.run.sh.yaml.ftl", root))
                .item();
        kubernetesClient.configMaps().resource(runSh).create();
    }

    /**
     * The git password of a job ({@code sas}, {@code dlt}: {@link graal.systems.system.GitRepositories}), sealed in
     * the job, opened HERE for the run's Secret only ({@code GRAAL_GIT_PASSWORD}, read by secretKeyRef) — never
     * in the model, the spec or a ConfigMap. ADDED to the entries already set (the bound connections, ADR 0109,
     * come before preRun: replacing them removed them from the run's Secret). True if there is one.
     */
    private boolean putGitPassword(Tenant tenant, Job job, String key, Map<String, Object> root) {
        Optional<String> password = graal.systems.system.GitRepositories.password(job.getOptions());
        if (password.isEmpty()) {
            return false;
        }
        String plain;
        try {
            plain = this.secretStore == null ? password.get()
                    : this.secretStore.open(tenant, graal.systems.system.GitRepositories.passwordKey(job.getId()), password.get());
        } catch (RuntimeException e) {
            throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("options.repository.password: unreadable, enter it again");
        }
        root.putIfAbsent("runCredentialsSecret", runCredentialsSecretName(key));
        Map<String, String> always = new LinkedHashMap<>();
        if (root.get(RUN_SECRET_ALWAYS) instanceof Map<?, ?> existing) {
            existing.forEach((k, v) -> always.put(String.valueOf(k), String.valueOf(v)));
        }
        always.put(RUN_CREDENTIALS_GIT_PASSWORD, plain);
        root.put(RUN_SECRET_ALWAYS, always);
        return true;
    }

    /**
     * ADR 0110: a {@code dlt} run. The repository is cloned by the platform's {@code git-clone} init container
     * ({@code job.yaml.ftl}, image {@code graal.runtime.images.dlt}: 501 {@code runtime-image/dlt} without it),
     * the only holder of the password; then a single ConfigMap ({@code run.sh}, {@link LocalRuntimeMode}) —
     * NOTHING else.
     */
    private void preDlt(KubernetesClient kubernetesClient, Tenant tenant, Job job, JobRun jobRun, String key, String namespace,
                        Map<String, Object> root, Map<String, InstanceType> instanceTypes) {
        String gitImage = this.runtimeImageResolver.require(RuntimeImageResolver.DLT);
        boolean password = putGitPassword(tenant, job, key, root);
        root.put(DltRunModel.MODEL, DltRunModel.model(job, jobRun, password, gitImage));
        root.put(GitCloneModel.MODEL, GitCloneModel.model(((graal.systems.system.DltOptions) job.getOptions()).getRepository(),
                password, gitImage));
        createLocalRuntimeResources(kubernetesClient, this.freemarkerRenderer, root, namespace, instanceTypes, "dlt.run.sh.yaml.ftl");
    }

    /**
     * ADR 0118: a {@code dbmate} run. The migrations repository is cloned by the {@code git-clone} init container
     * (platform dlt image); the main container is the {@code graal.runtime.images.dbmate} image (empty =
     * 501 {@code runtime-image/dbmate}). A single ConfigMap ({@code run.sh}).
     */
    private void preDbmate(KubernetesClient kubernetesClient, Tenant tenant, Job job, String key, String namespace,
                           Map<String, Object> root, Map<String, InstanceType> instanceTypes) {
        graal.systems.system.DbmateOptions options = (graal.systems.system.DbmateOptions) job.getOptions();
        this.runtimeImageResolver.require(RuntimeImageResolver.DBMATE);
        String gitImage = this.runtimeImageResolver.require(RuntimeImageResolver.DLT);
        boolean password = putGitPassword(tenant, job, key, root);
        root.put(DbmateRunModel.MODEL, DbmateRunModel.model(options));
        root.put(GitCloneModel.MODEL, GitCloneModel.model(options.getRepository(), password, gitImage));
        createLocalRuntimeResources(kubernetesClient, this.freemarkerRenderer, root, namespace, instanceTypes, "dbmate.run.sh.yaml.ftl");
    }

    private void preSpark(KubernetesClient kubernetesClient, Tenant tenant, KubernetesTarget target, Job job, JobRun jobRun, WithTargetAndMetadata withTargetAndMetadata, Identity identity, String
            namespace, List<ResolvedLibrary> libraries, Map<String, Object> root, String key, Map<String, InstanceType> instanceTypes) {

        // An infrastructure without metadata (that of the k3d seed): NullPointerException, run as 500
        // (measured on k3d on 2026-09-29).
        Object historyServer = withTargetAndMetadata.getMetadata() == null ? null
                : withTargetAndMetadata.getMetadata().any().get("spark-history-server-url");
        jobRun.getMetadata().set("spark-history-server-url", historyServer == null ? null : historyServer.toString());

        prepareSparkDistributed(job, instanceTypes, key, namespace, root);
        createSparkLocalResources(kubernetesClient, this.freemarkerRenderer, job, libraries, root, namespace, instanceTypes);
    }

    /**
     * DISTRIBUTED Spark (numberExecutors >= 2, ADR 0047; hive and apachesqoop since ADR 0105, lot H7): the model
     * BEFORE rendering run.sh. The run's Secret will carry the spark.authenticate secret of THIS run; so it exists,
     * even without identity.
     */
    static void prepareSparkDistributed(Job job, Map<String, InstanceType> instanceTypes, String key, String namespace,
                                        Map<String, Object> root) {
        SparkDistributedMode.model(job.getOptions(), instanceTypes, key, namespace).ifPresent(model -> {
            root.put(SPARK_DISTRIBUTED, model);
            root.putIfAbsent("runCredentialsSecret", runCredentialsSecretName(key));
            root.put(SPARK_AUTH_SECRET, newSparkAuthSecret());
        });
    }

    static final String SPARK_DISTRIBUTED = "sparkDistributed";
    static final String SPARK_AUTH_SECRET = "sparkAuthSecret";

    static String newSparkAuthSecret() {
        byte[] bytes = new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        return java.util.HexFormat.of().formatHex(bytes);
    }

    /**
     * DISTRIBUTED Spark (2026-10-10, F4.1, ADR 0047): the Service without IP, the master Job and the indexed Job
     * of the run's workers, rendered by {@code spark.distributed.yaml.ftl}, created AFTER the driver Job and
     * owned by it. Nothing else (neither Secret, nor SA, nor RoleBinding, nor CRD). Static for
     * {@code SparkDistributedRunObjectsTest}, which replays it against a simulated apiserver.
     */
    static void createSparkDistributedResources(KubernetesClient kubernetesClient, FreemarkerRenderer freemarkerRenderer,
                                                Map<String, Object> root, String namespace, HasMetadata owner) {
        root.put("ownerApiVersion", owner.getApiVersion());
        root.put("ownerKind", owner.getKind());
        root.put("ownerName", owner.getMetadata().getName());
        root.put("ownerUid", owner.getMetadata().getUid());
        java.io.InputStream yaml = freemarkerRenderer.renderFromTemplate("spark.distributed.yaml.ftl", root);
        for (HasMetadata item : kubernetesClient.load(yaml).items()) {
            kubernetesClient.resource(item).inNamespace(namespace).create();
        }
    }

    /**
     * LOCAL Spark (decision D1, 2026-09-29; {@link SparkLocalMode}): a single pod, the Job of
     * {@code job.yaml.ftl}, and three ConfigMaps — {@code run.sh}, {@code log4j.properties},
     * {@code log4j2.properties}. <strong>Nothing else</strong>: neither a pod templates ConfigMap (driver and
     * executors are no longer pods), nor ServiceAccount, nor RoleBinding (the {@code graal-scheduler} Role
     * forbids them, rule 8), nor {@code <key>-secret} Secret — it carried the {@code good} constant of
     * {@code spark.authenticate}, pointless in a single JVM, and {@code graal-run} receives no
     * Secret other than the run's (rule 9). Static so that {@code SparkLocalRunObjectsTest} replays it
     * against a simulated apiserver that refuses any other object.
     */
    static void createSparkLocalResources(KubernetesClient kubernetesClient, FreemarkerRenderer freemarkerRenderer, Job job,
                                          List<ResolvedLibrary> libraries, Map<String, Object> root, String namespace,
                                          Map<String, InstanceType> instanceTypes) {
        SparkOptions options = (SparkOptions) job.getOptions();

        root.put("main_file", libraries.stream().filter(l -> l.getLibrary().equals(options.getMainLibrary())).findFirst().orElseThrow());
        if (options.getPyFiles() != null) {
            root.put("py_files", libraries.stream().filter(l -> options.getPyFiles().contains(l.getLibrary())).collect(Collectors.toList()));
        }
        root.put("libraries", libraries.stream().filter(l -> !l.getLibrary().equals(options.getMainLibrary())).collect(Collectors.toList()));
        root.put("sparkLocal", SparkLocalMode.model(options, instanceTypes));

        for (String template : List.of("spark.log4j.properties.yaml.ftl", "spark.log4j2.properties.yaml.ftl", "spark.run.sh.yaml.ftl")) {
            ConfigMap configMap = kubernetesClient.configMaps().inNamespace(namespace)
                    .load(freemarkerRenderer.renderFromTemplate(template, root))
                    .item();
            kubernetesClient.configMaps().inNamespace(namespace).resource(configMap).create();
        }
    }

    private Mono<Void> preDocker(KubernetesClient kubernetesClient, Tenant tenant, String namespace, Map<String, Object> root, String key, KubernetesTarget target, Job job, JobRun jobRun) {
        // No more `run.sh` ConfigMap for a docker job (2026-11-25, follow-up of #934): NO pod mounted it — a docker
        // job, one-off (job.yaml.ftl, which no longer declares the run-command-volume volume for it) or continuous
        // (pod.yaml.ftl), runs its image entrypoint, or `command` preceded by the secrets fragment, inline. The
        // continuous.job.run.sh.yaml.ftl template now only serves the test benches (ExampleRunScriptsTest) and the
        // goldens. Rule 9 (backend/CLAUDE.md, ADR 0083): never a registry credential CARRIED BY THE JOB. `credentials`
        // is refused at job creation (JobManager); a job written before is ignored: the private image is pulled
        // with `<key>-pull`, created from the TENANT's registry secret (RegistryPullSecret).
        if (job.getOptions() instanceof DockerOptions docker && StringUtils.isNotEmpty(docker.getCredentials())) {
            log.warn("Docker job {}: job credentials ignored (rule 9), image {} is pulled with the tenant's registry secret if it declares one",
                    job.getId(), docker.getImage());
        }
        return Mono.empty();
    }

    @SneakyThrows
    @Override
    public Mono<Map<String, Object>> scheduleInfo(Tenant tenant, Job job) {
        return Mono.just(new HashMap<>());
//        KubernetesTarget target = (KubernetesTarget) tenant.getTarget();
//        return this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
//            String namespace = target.getNamespace();
//
//            Map<String, Object> infos = new HashMap<>();
//
//            Run run = new Run();
//            run.setId("${run.id}");
//            run.setName("${run.name}");
//            run.setDescription("${run.description}");
//            run.setParameters(Collections.singletonList("${run.parameters}"));
//            run.setStatus("${run.status}");
//
//            Map<String, Object> root = new HashMap<>();
//            root.put("tenant", tenant);
//            root.put("target", target);
//            root.put("job", job);
//            root.put("run", run);
//            root.put("kubeConfig", kubernetesClient.getConfiguration());
//            String key = Utils.sig40(job.getId(), run.getId());
//            root.put(KEY, key);
//
////            String kubeConfig;
////            try {
////                kubeConfig = Serialization.yamlMapper().writeValueAsString(new ConfigMapBuilder()
////                        .withNewMetadata()
////                        .withNamespace(namespace)
////                        .withName(key + "-kubeconfig-configmap")
////                        .addToLabels(KubernetesUtils.JOB_ID, job.getId())
////                        .addToLabels(KubernetesUtils.RUN_ID, run.getId())
////                        .endMetadata()
////                        .addToData("config", Serialization.yamlMapper().writeValueAsString(kubernetesClient.getConfiguration()))
////                        .build());
////            } catch (JacksonException e) {
////                throw new RuntimeException(e);
////            }
//            StringBuilder builder = new StringBuilder();
//            builder
////                    .append(kubeConfig)
////                    .append("\n")
//                    .append(((ByteArrayInputStream) this.freemarkerRenderer.renderFromTemplate("job.yaml.ftl", root)).readAllBytes())
//                    .append("\n");
//            if (job.getOptions() instanceof SparkOptions) {
//                builder
//                        .append(((ByteArrayInputStream) this.freemarkerRenderer.renderFromTemplate("spark.run.sh.yaml.ftl", root)).readAllBytes())
//                        .append("\n")
//                        .append(((ByteArrayInputStream) this.freemarkerRenderer.renderFromTemplate("spark.log4j.properties.yaml.ftl", root)).readAllBytes())
//                        .append("\n");
//            } else if (job.getOptions() instanceof BashOptions) {
//                builder
//                        .append(((ByteArrayInputStream) this.freemarkerRenderer.renderFromTemplate("bash.run.sh.yaml.ftl", root)).readAllBytes())
//                        .append("\n");
//            }
//            infos.put("target", builder.toString());
//            return infos;
//        }).subscribeOn(Schedulers.boundedElastic());
    }

    @SneakyThrows
    @Override
    public Mono<String> findRemoteStatusByJobAndRun(Tenant tenant, Job job, JobRun jobRun) {
        return asTenantSystem(tenant, getTarget(tenant, jobRun.getInfrastructureId(), jobRun.getDeviceId()))
                .flatMap(i -> {
                    if (graal.systems.system.DeviceModes.isAgent(i)) {
                        // ADR 0085: the status of a device agent run comes from its events, not from an apiserver.
                        return Mono.just("unknown");
                    }
                    KubernetesTarget target = (KubernetesTarget) i.getTarget();
                    return this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
                        String namespace = this.namespaceUtils.getRunNamespace(tenant, target);

                        io.fabric8.kubernetes.api.model.batch.v1.Job remoteJob = kubernetesClient.batch().v1()
                                .jobs().inNamespace(namespace).withName(Utils.sig40("job-" + job.getId() + "-" + jobRun.getId()) + "-job").get();
                        if (remoteJob == null) {
                            return "unknown";
                        }

                        JobStatus status = remoteJob.getStatus();
                        if (status.getActive() != null && status.getActive() > 0) {
                            return "running";
                        }
                        return status.getConditions().stream()
                                .filter(c -> "True".equals(c.getStatus()))
                                .filter(c -> "Complete".equals(c.getType()) || "Failed".equals(c.getType()))
                                .findAny()
                                .map(c -> {
                                    if ("Complete".equals(c.getType())) {
                                        return "complete";
                                    } else if ("Failed".equals(c.getType())) {
                                        return "failed";
                                    } else {
                                        throw new RuntimeException("Unknown type on condition: " + c);
                                    }
                                })
                                .orElse("running");
                    });
                }).onErrorResume(e -> {
                    log.error("Can not get status for job {} and run {}", job.getId(), jobRun.getId(), e);
                    return Mono.just("unknown");
                }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * The Kubernetes cleanup of a PROJECT being deleted (2026-11-25, same flaw as {@code cleanForJob} before #926):
     * only the infrastructures and devices where the project's runs ran ({@code runs}: distinct pairs of
     * {@code s_system.run}, {@code JobRepositoryAdapter#findRunTargetsByProject}), in parallel, each bounded by
     * {@link #jobCleanupTimeout} (30 s). A silent target no longer prevents the project deletion (202): its
     * objects are named in the log as WARN and picked up by the {@code clean-tenant} action (their jobs no longer
     * exist in the database). Before, ALL the tenant's targets, without bound: {@code DELETE /projects/{id}}
     * exceeded 15 min on the local stack (900 s measured on 2026-11-25), fabric8 exhausting its retries on each
     * infrastructure with an expired token. A run without infrastructure or device keeps the sweep of all of them
     * (bounded). Deletion still bounded by {@code tenant_id} and {@code project_id}; targets read under the
     * tenant's system identity, as for a job.
     */
    @Override
    public Mono<Void> cleanForProject(Tenant tenant, Project project, List<JobRun> runs) {
        Map<String, String> labels = new java.util.LinkedHashMap<>();
        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
        labels.put(KubernetesUtils.PROJECT_ID, project.getId());
        return cleanWhereRunsRan(tenant, new CleanupSubject("project", "Project", project.getId(), project.getName(), labels), runs);
    }

    /**
     * Cleanup timeout of a deleted job or project, PER infrastructure or device (2026-11-24). Beyond it, the
     * remaining objects are named in the log and left: the {@code clean-tenant} action ({@link #cleanTarget})
     * sweeps them when the target answers again. Without a bound, an unreachable target held {@code DELETE
     * /jobs/{id}} for ~15 min: fabric8 exhausts its retries (10, with exponential backoff from 100 ms: ~100 s per
     * call) for each of the six types, in series.
     */
    static final java.time.Duration JOB_CLEANUP_TIMEOUT = java.time.Duration.ofSeconds(30);
    /** {@link #JOB_CLEANUP_TIMEOUT}, adjustable by tests. */
    java.time.Duration jobCleanupTimeout = JOB_CLEANUP_TIMEOUT;
    /** What a stopped run leaves besides its program (ConfigMaps, Services, NetworkPolicies…): its cancel waits no longer for it. */
    java.time.Duration leftoversTimeout = java.time.Duration.ofSeconds(10);

    /**
     * The Kubernetes cleanup of a job being deleted (2026-11-24, ADR 0114 clarification of 2026-11-24):
     * <ul>
     *   <li>only the infrastructures and devices where its runs ran ({@code run.infrastructure_id},
     *       {@code run.device_id}) — before, ALL those the tenant sees, global ones included, and the slowest
     *       held up the deletion; a run with neither (old, never placed) keeps the sweep of all;</li>
     *   <li>in parallel, each bounded by {@link #jobCleanupTimeout}: an unreachable target no longer prevents
     *       the job deletion (contract unchanged: 202), its objects are named in the log (labels, namespace) and
     *       left to the {@code clean-tenant} action, which deletes the objects of an unknown job.</li>
     * </ul>
     * The tenant's infrastructures and devices are read under its SYSTEM identity ({@link
     * graal.systems.core.SystemAuthentications#system}, bounded to the tenant), not under the caller's (2026-11-25):
     * filtered by the caller's permissions, the lists silently dropped a target where the job ran and that the
     * caller does not read, and its objects remained. The permission to delete the job was decided beforehand;
     * the deletion remains bounded by the job's {@code tenant_id}, {@code project_id} and {@code job_id} labels.
     */
    @Override
    public Mono<Void> cleanForJob(Tenant tenant, Job job, List<JobRun> runs) {
        Map<String, String> labels = new java.util.LinkedHashMap<>();
        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
        labels.put(KubernetesUtils.PROJECT_ID, job.getProjectId());
        labels.put(KubernetesUtils.JOB_ID, job.getId());
        return cleanWhereRunsRan(tenant, new CleanupSubject("job", "Job", job.getId(), job.getName(), labels), runs);
    }

    /**
     * What is being deleted (a job, a project): its name in the log and the labels that BOUND the deletion. Those
     * in the log of left objects are the tenant and the deleted object ({@code tenant_id=…, job_id=…} or {@code
     * project_id=…}).
     */
    record CleanupSubject(String kind, String title, String id, String name, Map<String, String> labels) {

        String leftLabels() {
            String own = "job".equals(this.kind) ? KubernetesUtils.JOB_ID : KubernetesUtils.PROJECT_ID;
            return KubernetesUtils.TENANT_ID + "=" + this.labels.get(KubernetesUtils.TENANT_ID) + ", " + own + "=" + this.labels.get(own);
        }
    }

    /** {@link #cleanForJob} and {@link #cleanForProject}: the targets of the runs, in parallel, each bounded. */
    private Mono<Void> cleanWhereRunsRan(Tenant tenant, CleanupSubject subject, List<JobRun> runs) {
        List<JobRun> known = runs == null ? List.of() : runs;
        Set<String> infrastructureIds = known.stream().map(JobRun::getInfrastructureId).filter(StringUtils::isNotBlank)
                .collect(Collectors.toCollection(TreeSet::new));
        Set<String> deviceIds = known.stream().map(JobRun::getDeviceId).filter(StringUtils::isNotBlank)
                .collect(Collectors.toCollection(TreeSet::new));
        boolean everywhere = known.stream().anyMatch(r -> StringUtils.isBlank(r.getInfrastructureId()) && StringUtils.isBlank(r.getDeviceId()));
        if (!everywhere && infrastructureIds.isEmpty() && deviceIds.isEmpty()) {
            log.debug("Cleanup of {} {}: no run placed, nothing to delete in Kubernetes", subject.kind(), subject.id());
            return Mono.empty();
        }
        // Mono.when, not Mono.zip: zip CANCELS the other sources as soon as a Mono<Void> completes
        // empty — the device list (often empty) finished first, and the cleanup of the
        // infrastructures was cancelled before having deleted anything (DELETE /jobs on dev, 2026-10-02).
        // The TENANT's infrastructures and devices, under its system identity (2026-11-25): a list filtered by the
        // caller's permissions silently dropped a target where the job ran and that the caller does not read.
        return Mono.when(
                asTenantSystem(tenant, this.infrastructureManagerInputPort.findInfrastructures(tenant))
                        .filter(i -> everywhere || infrastructureIds.contains(i.getId()))
                        .collectList()
                        .flatMap(found -> {
                            warnUnmatched(subject, "infrastructure", everywhere, infrastructureIds, found.stream().map(Infrastructure::getId).toList());
                            return Flux.fromIterable(found)
                                    .flatMap(i -> cleanBounded(tenant, subject, "the infrastructure", i.getId(), i.getName(), (KubernetesTarget) i.getTarget()))
                                    .then();
                        }),
                deviceIds.isEmpty() && !everywhere ? Mono.empty() : asTenantSystem(tenant, this.deviceManagerInputPort.findAllDevices(tenant))
                        .filter(d -> everywhere || deviceIds.contains(d.getId()))
                        .collectList()
                        .flatMap(found -> {
                            warnUnmatched(subject, "device", everywhere, deviceIds, found.stream().map(Device::getId).toList());
                            return Flux.fromIterable(found)
                                    // ADR 0027: an enrolled device that has not set its kubeconfig yet has nothing to clean up.
                                    // ADR 0085: a device in agent mode has neither apiserver nor kubeconfig; its cleanup goes through its commands.
                                    .filter(d -> d.getTarget() instanceof KubernetesTarget && !graal.systems.system.DeviceModes.isAgent(d))
                                    // Security review of K4 (2026-11-25): the apiserver's address replayed, as before a run.
                                    .filter(d -> deviceReachable(d, "Cleanup of " + subject.kind() + " " + subject.id()))
                                    .flatMap(d -> cleanBounded(tenant, subject, "the device", d.getId(), d.getName(), (KubernetesTarget) d.getTarget()))
                                    .then();
                        })
        ).then();
    }

    /** {@code targets}, read under the tenant's system identity ({@link #cleanForJob}). */
    private <T> Flux<T> asTenantSystem(Tenant tenant, Flux<T> targets) {
        return targets.contextWrite(org.springframework.security.core.context.ReactiveSecurityContextHolder.withAuthentication(
                graal.systems.core.SystemAuthentications.system(tenant.getId(), this.issuers)));
    }

    /**
     * {@code target}, where a run already is, read under the tenant's system identity. Whoever follows, cancels or
     * deletes a run has been checked on its job and its project. Asked for {@code /infrastructure/read} as well, a
     * member whose role is on the project alone was refused. Starting a run still asks for it.
     */
    private <T> Mono<T> asTenantSystem(Tenant tenant, Mono<T> target) {
        return graal.systems.core.SystemAuthentications.runAsSystem(target, tenant.getId(), this.issuers);
    }

    /** The Keycloak origin, for the tenant's system identity ({@link #cleanForJob}). Empty: the internal origin. */
    @Setter
    @Value("${keycloak.issuers:}")
    private String issuers;

    /**
     * A target where a run of the job (or project) ran ({@code run.infrastructure_id}, {@code run.device_id}) and
     * that is no longer among the tenant's (deleted, or a private one removed): its objects are not deleted here,
     * we say so (2026-11-25).
     */
    private static void warnUnmatched(CleanupSubject subject, String kind, boolean everywhere, Set<String> wanted, List<String> found) {
        if (everywhere) {
            return;
        }
        Set<String> missing = new TreeSet<>(wanted);
        found.forEach(missing::remove);
        if (!missing.isEmpty()) {
            log.warn("Cleanup of {} {} ({}): {} {} of the runs not found for the tenant — Kubernetes objects possibly left "
                    + "(labels {}), not deleted here", subject.kind(), subject.id(), subject.name(), kind, missing, subject.leftLabels());
        }
    }

    private Mono<Void> cleanBounded(Tenant tenant, CleanupSubject subject, String kind, String id, String name, KubernetesTarget target) {
        log.info("Cleanup of {} {} on {} {} (Jobs, pods, ConfigMaps of all its runs)", subject.kind(), subject.id(), kind, id);
        return Mono.defer(() -> cleanOnTarget(tenant, subject, target))
                .timeout(this.jobCleanupTimeout)
                .onErrorResume(error -> {
                    String namespace;
                    try {
                        namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                    } catch (RuntimeException e) {
                        namespace = "?";
                    }
                    String cause = error instanceof java.util.concurrent.TimeoutException
                            ? "no response within " + this.jobCleanupTimeout.toSeconds() + " s" : String.valueOf(error.getMessage());
                    // The remaining objects, named: the job (or project) is deleted anyway (the contract does not change).
                    log.warn("{} {} ({}) deleted, Kubernetes objects LEFT on {} {} ({}): namespace {}, labels {} "
                                    + "(Jobs, Deployments, Services, ConfigMaps, NetworkPolicies, pods) — {}; the clean-tenant action deletes them when the target answers",
                            subject.title(), subject.id(), subject.name(), kind, id, name, namespace, subject.leftLabels(), cause);
                    log.debug("Cause of the incomplete cleanup of {} {} on {} {}", subject.kind(), subject.id(), kind, id, error);
                    return Mono.empty();
                });
    }

    private Mono<Void> cleanOnTarget(Tenant tenant, CleanupSubject subject, KubernetesTarget target) {
        return this.kubernetesClientFactory.usingKubeClientWhen(target, kubernetesClient -> {
            String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
            // In error if a type remains (unreachable target): cleanBounded then names the objects left.
            return this.kubernetesUtils.deleteResourcesWithLabelsOrFail(kubernetesClient, namespace, new HashMap<>(subject.labels()));
        });
    }

    /**
     * Stops a run: its objects are deleted where it runs. In ERROR ({@code RUN_NOT_STOPPED}, 502) when its PROGRAM may go on:
     * its cluster did not answer, or did not delete the object that holds it ({@link #stopOnTarget}). Until 2026-12-28 each
     * failure was logged and swallowed: the run was written "killed" while its pods went on, and nothing looked at it again (the
     * periodic cleanup only deletes the objects of runs the database no longer knows). An infrastructure or a device that
     * no longer exists in graal has nothing left to ask: the run is stopped, as far as graal can tell.
     */
    @Override
    public Mono<Void> cleanForRun(Tenant tenant, Job job, JobRun jobRun) {
        if (StringUtils.isNotBlank(jobRun.getInfrastructureId())) {
            return asTenantSystem(tenant, this.infrastructureManagerInputPort.findInfrastructureById(tenant, jobRun.getInfrastructureId()))
                    .switchIfEmpty(Mono.fromRunnable(() -> log.warn("Cleanup of run {}: infrastructure {} not found, nothing deleted", jobRun.getId(), jobRun.getInfrastructureId())))
                    .flatMap(i -> {
                        log.info("Cleanup of run {} on infrastructure {} (Job, pods, ConfigMaps…)", jobRun.getId(), i.getId());
                        return stopOnTarget(tenant, job, jobRun, "infrastructure " + i.getId() + " (" + i.getName() + ")", (KubernetesTarget) i.getTarget());
                    });
        } else if (StringUtils.isNotBlank(jobRun.getDeviceId())) {
            return asTenantSystem(tenant, this.deviceManagerInputPort.findDeviceById(tenant, jobRun.getDeviceId()))
                    .filter(d -> d.getTarget() instanceof KubernetesTarget)
                    .flatMap(i -> {
                        if (!deviceReachable(i, "Cleanup of run " + jobRun.getId())) {
                            return Mono.error(StandardErrorCodes.RUN_NOT_STOPPED.badGateway(jobRun.getId(), "server_not_allowed"));
                        }
                        log.debug("Delete for run {}/{} on {}/{}", jobRun.getId(), jobRun.getName(), i.getId(), i.getName());
                        return stopOnTarget(tenant, job, jobRun, "device " + i.getId() + " (" + i.getName() + ")", (KubernetesTarget) i.getTarget());
                    });
        }
        log.warn("Cleanup of run {}: neither infrastructure nor device, nothing deleted", jobRun.getId());
        return Mono.just(false).then();
    }

    /**
     * {@link #cleanForRun} on its target, in two steps, each bounded: somebody waits for the answer of their cancel. First what
     * holds the program: a failure is that of the cancel, and the rest stays, network policies included, for the program that may
     * go on. Then the rest, which runs nothing: whatever happens to it, the run is stopped.
     */
    private Mono<Void> stopOnTarget(Tenant tenant, Job job, JobRun jobRun, String where, KubernetesTarget target) {
        return this.kubernetesClientFactory.usingKubeClientWhen(target, kubernetesClient -> {
                    String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                    Map<String, String> labels = new HashMap<>();
                    labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
                    labels.put(KubernetesUtils.PROJECT_ID, job.getProjectId());
                    labels.put(KubernetesUtils.JOB_ID, job.getId());
                    labels.put(KubernetesUtils.RUN_ID, jobRun.getId());
                    return this.kubernetesUtils.deleteProgramWithLabels(kubernetesClient, namespace, labels, job.isContinuous())
                            .timeout(this.jobCleanupTimeout)
                            .then(Mono.defer(() -> this.kubernetesUtils.deleteResourcesWithLabels(kubernetesClient, namespace, labels))
                                    .timeout(this.leftoversTimeout)
                                    .onErrorResume(error -> {
                                        log.warn("Run {}/{} stopped on {}, some of its objects may be left (namespace {}, labels {}): {}",
                                                jobRun.getId(), jobRun.getName(), where, namespace, labels, String.valueOf(error.getMessage()));
                                        return Mono.empty();
                                    }));
                })
                .onErrorMap(error -> {
                    String reason = error instanceof java.util.concurrent.TimeoutException
                            ? "no answer within " + this.jobCleanupTimeout.toSeconds() + " s" : KubernetesInfrastructureAccessCheck.reason(error);
                    log.warn("Run {}/{} NOT stopped on {}: {} — {}", jobRun.getId(), jobRun.getName(), where, reason,
                            KubernetesInfrastructureAccessCheck.detail(error));
                    return StandardErrorCodes.RUN_NOT_STOPPED.badGateway(jobRun.getId(), reason);
                });
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, Job job, JobRun jobRun, String cursor) {
        // Unreadable cursor: caller error (400), thrown before any call to Kubernetes.
        LogCursor position;
        try {
            position = LogCursor.parse(cursor);
        } catch (RuntimeException e) {
            return Mono.error(StandardErrorCodes.INVALID_LOG_CURSOR.wrapAsException(e.getMessage()));
        }
        return asTenantSystem(tenant, getTarget(tenant, jobRun.getInfrastructureId(), jobRun.getDeviceId()))
                .flatMap(i -> {
                    KubernetesTarget target = (KubernetesTarget) i.getTarget();
                    String key = Utils.sig40(job.getId(), jobRun.getId());
                    String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                    return this.kubernetesClientFactory.usingKubeClientWhen(target, kubernetesClient -> Blocking.call(() -> {
                        // All the pods of the run (Spark/Flink members, YARN containers included), like journal().
                        List<Pod> pods = kubernetesClient.pods().inNamespace(namespace)
                                .withLabel(KubernetesUtils.RUN_ID, jobRun.getId())
                                .list().getItems();
                        return RunLogReader.read(pods, key, jobRun.getCreated(), position, LOG_READ_LIMIT_BYTES,
                                (pod, container, since, limitBytes, tailLines) -> {
                                    var read = kubernetesClient.pods().inNamespace(namespace).withName(pod)
                                            .inContainer(container)
                                            .usingTimestamps()
                                            .limitBytes(limitBytes);
                                    if (since == null) {
                                        return read.getLog();
                                    }
                                    var fromCursor = read.sinceTime(DateTimeFormatter.ISO_INSTANT.format(since));
                                    return tailLines > 0 ? fromCursor.tailingLines(tailLines).getLog() : fromCursor.getLog();
                                });
                    }));
                });
    }

    @Override
    public Flux<String> getFiles(Tenant tenant, Job job, JobRun jobRun) {
        List<String> files = new ArrayList<>();
//        files.add("job.yaml");
//        files.add("run.sh.yaml");
//        files.add("run.sh");
//        files.add("unseal.properties");
        if (job.getOptions() instanceof SparkOptions) {
            files.add("log4j.properties");
            files.add("log4j2.properties");
//            files.add("log4j.yaml.properties");
//            files.add("templates.yaml");
        }
        return Flux.fromIterable(files);
    }

    @SneakyThrows
    @Override
    public Mono<Pair<String, byte[]>> getFile(Tenant tenant, Job job, JobRun jobRun, String filename) {
        return this.identityRepositoryAdapter.findIdentityById(tenant, job.getIdentityId())
                .flatMap(identity -> getTarget(tenant, jobRun.getInfrastructureId(), jobRun.getDeviceId())
                        .flatMap(i -> {
                            KubernetesTarget target = (KubernetesTarget) i.getTarget();
                            return this.kubernetesClientFactory.usingKubeClientWhen(target, kubernetesClient -> {
                                String namespace = this.namespaceUtils.getRunNamespace(tenant, target);

                                Map<String, Object> root = new HashMap<>();
                                root.put("tenant", tenant);
                                root.put("target", target);
                                root.put("namespace", namespace);
                                root.put("platformIps", this.platformIps);
                                root.put("job", job);
                                root.put("identity", identity);
                                root.put("run", jobRun);
                                graal.systems.system.LogicalDate.of(jobRun).ifPresent(d -> root.put("logicalDate", d));
                                graal.systems.system.RunAttempt.attempt(jobRun).ifPresent(a -> root.put("attempt", a));
                                graal.systems.system.RunAttempt.workflowRun(jobRun).ifPresent(w -> root.put("workflowRunId", w));
                                graal.systems.system.RunAttempt.parameters(jobRun).ifPresent(p -> root.put("workflowParameters", p));
                                graal.systems.system.TriggerContext.trigger(jobRun).ifPresent(t -> root.put("triggerId", t));
                                graal.systems.system.TriggerContext.event(jobRun).ifPresent(t -> root.put("triggerEvent", t));
                                root.put("kubeConfig", kubernetesClient.getConfiguration());
                                String key = Utils.sig40(job.getId(), jobRun.getId());
                                root.put(KEY, key);
                                TemplateTypes.withJobType(root);

                                enrichMetadataWithDebug(job);

                                if (job.getOptions() instanceof SparkOptions) {
                                    switch (filename) {
//                                case "templates.yaml":
//                                    return Mono.just(Pair.of(MediaType.TEXT_PLAIN_VALUE, new ByteArrayInputStream(getTemplatesConfigMap(tenant, job, run, namespace, key).getBytes(StandardCharsets.UTF_8)).readAllBytes()));
                                        case "log4j.properties":
                                            return Mono.just(Pair.of(MediaType.TEXT_PLAIN_VALUE, ((ByteArrayInputStream) this.freemarkerRenderer.renderFromTemplate("spark.log4j.properties.ftl", root)).readAllBytes()));
                                        case "log4j2.properties":
                                            return Mono.just(Pair.of(MediaType.TEXT_PLAIN_VALUE, ((ByteArrayInputStream) this.freemarkerRenderer.renderFromTemplate("spark.log4j2.properties.ftl", root)).readAllBytes()));
//                                case "log4j.properties.yaml":
//                                    return Mono.just(Pair.of(MediaType.TEXT_PLAIN_VALUE, ((ByteArrayInputStream) this.freemarkerRenderer.renderFromTemplate("spark.log4j.properties.yaml.ftl", root)).readAllBytes()));
//                                case "run.sh":
//                                    return Mono.just(Pair.of(MediaType.TEXT_PLAIN_VALUE, ((ByteArrayInputStream) this.freemarkerRenderer.renderFromTemplate("spark.run.sh.ftl", root)).readAllBytes()));
//                                case "run.sh.yaml":
//                                    return Mono.just(Pair.of(MediaType.TEXT_PLAIN_VALUE, ((ByteArrayInputStream) this.freemarkerRenderer.renderFromTemplate("spark.run.sh.yaml.ftl", root)).readAllBytes()));
                                    }
                                } else if (job.getOptions() instanceof BashOptions) {
                                    switch (filename) {
//                                case "run.sh":
//                                    return Mono.just(Pair.of(MediaType.TEXT_PLAIN_VALUE, ((ByteArrayInputStream) this.freemarkerRenderer.renderFromTemplate("bash.run.sh.ftl", root)).readAllBytes()));
//                                case "run.sh.yaml":
//                                    return Mono.just(Pair.of(MediaType.TEXT_PLAIN_VALUE, ((ByteArrayInputStream) this.freemarkerRenderer.renderFromTemplate("bash.run.sh.yaml.ftl", root)).readAllBytes()));
                                    }
                                } else if (job.getOptions() instanceof PythonOptions) {
                                    switch (filename) {
//                                case "run.sh":
//                                    return Mono.just(Pair.of(MediaType.TEXT_PLAIN_VALUE, ((ByteArrayInputStream) this.freemarkerRenderer.renderFromTemplate("python.run.sh.ftl", root)).readAllBytes()));
//                                case "run.sh.yaml":
//                                    return Mono.just(Pair.of(MediaType.TEXT_PLAIN_VALUE, ((ByteArrayInputStream) this.freemarkerRenderer.renderFromTemplate("python.run.sh.yaml.ftl", root)).readAllBytes()));
                                    }
                                } else if (job.getOptions() instanceof FlinkOptions) {
                                    switch (filename) {
//                                case "run.sh":
//                                    return Mono.just(Pair.of(MediaType.TEXT_PLAIN_VALUE, ((ByteArrayInputStream) this.freemarkerRenderer.renderFromTemplate("flink.run.sh.ftl", root)).readAllBytes()));
//                                case "run.sh.yaml":
//                                    return Mono.just(Pair.of(MediaType.TEXT_PLAIN_VALUE, ((ByteArrayInputStream) this.freemarkerRenderer.renderFromTemplate("flink.run.sh.yaml.ftl", root)).readAllBytes()));
                                    }
                                } else if (job.getOptions() instanceof DaskOptions) {
                                    switch (filename) {
//                                case "kubernetes.yaml":
//                                    return Mono.just(Pair.of(MediaType.TEXT_PLAIN_VALUE, ((ByteArrayInputStream) this.freemarkerRenderer.renderFromTemplate("kubernetes.yaml", root)).readAllBytes()));
//                                case "kubernetes.yaml.yaml":
//                                    return Mono.just(Pair.of(MediaType.TEXT_PLAIN_VALUE, ((ByteArrayInputStream) this.freemarkerRenderer.renderFromTemplate("kubernetes.yaml.yaml.ftl", root)).readAllBytes()));
//                                case "run.sh":
//                                    return Mono.just(Pair.of(MediaType.TEXT_PLAIN_VALUE, ((ByteArrayInputStream) this.freemarkerRenderer.renderFromTemplate("dask.run.sh.ftl", root)).readAllBytes()));
//                                case "run.sh.yaml":
//                                    return Mono.just(Pair.of(MediaType.TEXT_PLAIN_VALUE, ((ByteArrayInputStream) this.freemarkerRenderer.renderFromTemplate("dask.run.sh.yaml.ftl", root)).readAllBytes()));
                                    }
                                }

                                switch (filename) {
                                    case SECRETS_FILE:
                                        return (job.getSecrets() != null ? this.secretManagerInputPort.findSecretsByIds(tenant, job.getSecrets()) : Flux.empty())
                                                .collectList()
                                                .map(e -> {
                                                    Map<String, Object> result = new HashMap<>(root);
                                                    result.put("secrets", e);
                                                    return result;
                                                })
                                                .map(map -> Pair.of(MediaType.TEXT_PLAIN_VALUE, ((ByteArrayInputStream) this.freemarkerRenderer.renderFromTemplate("unseal.properties.ftl", map)).readAllBytes())
                                                );
//                            case "job.yaml":
//                                return Mono.just(Pair.of(MediaType.TEXT_PLAIN_VALUE, ((ByteArrayInputStream) this.freemarkerRenderer.renderFromTemplate("job.yaml.ftl", root)).readAllBytes()));
                                }
                                return null;
                            });
                        }));
    }

    @Override
    public Mono<Void> prepareTarget(Tenant tenant) {
//        KubernetesTarget target = (KubernetesTarget) tenant.getTarget();
//        return this.kubernetesClientFactory.usingKubeClientWhen(target, kubernetesClient -> {
//
//            // Create StorageClass
//            return null;
//        });
        return Mono.empty();
    }

    /**
     * Timeout of the {@code clean-tenant} action PER target (2026-11-24): it is the one that deletes the objects
     * that a {@code DELETE /jobs/{id}} had to leave on an unreachable target ({@link #cleanForJob}); a target
     * still silent no longer holds it ~15 min, it is named in the log and skipped.
     */
    @Value("${graal.system.orphan-sweep.target-timeout:PT60S}")
    java.time.Duration targetCleanupTimeout = java.time.Duration.ofSeconds(60);

    /** Floor of {@link #orphanMinAge}: a lower value is raised (and said in the log). */
    static final java.time.Duration ORPHAN_MIN_AGE_FLOOR = java.time.Duration.ofMinutes(15);

    /**
     * Minimum age of an object for the orphan cleanup ({@code clean-tenant} and its periodic sweep) to
     * consider it (security review of K4, 2026-11-25, MAJOR): PT1H by default, never less than 15 min. A run's row
     * is written in the SAME R2DBC transaction as the creation of its objects ({@code
     * JobManager#createRunForJob}) and is only visible at commit, AFTER them: a pass within that window saw an
     * "unknown" run and deleted the Job, the ConfigMaps, the NetworkPolicies and the pods of a run that was
     * starting. The window has no written bound: each call to the apiserver can last ~100 s (fabric8: 10 attempts
     * with exponential backoff), a run makes about ten in series (Secret, ConfigMaps, NetworkPolicies, Job, pull
     * secret), plus the wait for a managed KDC (≤ 60 s) — a quarter of an hour in the worst measurable case,
     * hence one hour.
     */
    @Value("${graal.system.orphan-sweep.min-age:PT1H}")
    java.time.Duration orphanMinAge = java.time.Duration.ofHours(1);

    /** The clock of the orphan cleanup; adjustable by tests. */
    java.time.Clock orphanClock = java.time.Clock.systemUTC();

    /**
     * The time of a target's apiserver (security review of K2/K4, 2026-11-25, minor 2): the age of an object is
     * measured by the clock that set its {@code creationTimestamp}. A device apiserver one hour behind graal-api
     * made a run BEING CREATED pass for a one-hour-old orphan. Adjustable by tests.
     */
    java.util.function.Function<KubernetesClient, Optional<Instant>> apiserverClock = KubernetesUtils::apiserverTime;

    /**
     * The instant of a target's cleanup: the OLDEST of graal-api's time and the apiserver's — an object
     * is only old if it is old for both clocks (apiserver behind: its time; ahead: graal-api's,
     * the cleanup waits). Unreadable apiserver time: the target is refused (error, named by the caller).
     */
    static Instant orphanNow(Instant graalNow, Optional<Instant> apiserverNow, java.time.Duration minAge, String tenantId) {
        if (apiserverNow.isEmpty()) {
            throw new IllegalStateException("unreadable apiserver time: the age of the objects cannot be measured, target skipped");
        }
        java.time.Duration skew = java.time.Duration.between(apiserverNow.get(), graalNow).abs();
        if (skew.compareTo(minAge.dividedBy(2)) > 0) {
            log.warn("clean-tenant {}: the apiserver clock is offset by {} s from graal-api's; the age of the objects is measured by the older one",
                    tenantId, skew.toSeconds());
        }
        return graalNow.isBefore(apiserverNow.get()) ? graalNow : apiserverNow.get();
    }

    java.time.Duration effectiveOrphanMinAge() {
        java.time.Duration configured = this.orphanMinAge;
        if (configured == null || configured.compareTo(ORPHAN_MIN_AGE_FLOOR) < 0) {
            log.warn("graal.system.orphan-sweep.min-age={} raised to {} (floor: a run being created is never targeted)",
                    configured, ORPHAN_MIN_AGE_FLOOR);
            return ORPHAN_MIN_AGE_FLOOR;
        }
        return configured;
    }

    /**
     * Where a device is allowed to send graal-api (ADR 0027): replayed before the cleanup of a device (security
     * review of K4, 2026-11-25), as before every run ({@code JobManager#deviceReadyForRun}) — the allowlist may
     * have changed since the kubeconfig was written. Without a policy (context mounted wrong), no device is reached.
     */
    private graal.systems.system.domain.DeviceApiserverPolicy deviceApiserverPolicy;

    @Autowired(required = false)
    public void setDeviceApiserverPolicy(graal.systems.system.domain.DeviceApiserverPolicy deviceApiserverPolicy) {
        this.deviceApiserverPolicy = deviceApiserverPolicy;
    }

    /** A device whose kubeconfig targets an allowed address; otherwise named in the log and skipped. */
    boolean deviceReachable(Device device, String why) {
        KubernetesTarget target = (KubernetesTarget) device.getTarget();
        Optional<String> refusal = this.deviceApiserverPolicy == null
                ? Optional.of("no device apiserver policy in this process")
                : this.deviceApiserverPolicy.violation(target.getKubeconfig());
        refusal.ifPresent(r -> log.warn("{}: device {} ({}) skipped, apiserver refused — {}", why, device.getId(), device.getName(), r));
        return refusal.isEmpty();
    }

    @Override
    public Mono<Void> cleanTarget(Tenant tenant) {
        return cleanTarget(tenant, candidate -> true);
    }

    @Override
    public Mono<Void> cleanTarget(Tenant tenant, java.util.function.Predicate<String> confirmed) {
        return this.infrastructureManagerInputPort.findInfrastructures(tenant)
                // An infrastructure without a Kubernetes target has nothing to clean up (the periodic cleanup, 2026-11-25,
                // goes over all tenants: a failed cast stopped the sweep of the whole tenant).
                .filter(i -> i.getTarget() instanceof KubernetesTarget)
                .flatMap(i -> {
                    KubernetesTarget target = (KubernetesTarget) i.getTarget();
                    return cleanOneTarget(tenant, target, confirmed)
                            .timeout(this.targetCleanupTimeout)
                            .onErrorResume(error -> {
                                log.warn("clean-tenant {}: infrastructure {} ({}) skipped — {}", tenant.getId(), i.getId(), i.getName(),
                                        error instanceof java.util.concurrent.TimeoutException
                                                ? "no response within " + this.targetCleanupTimeout.toSeconds() + " s" : String.valueOf(error.getMessage()));
                                return Mono.empty();
                            });
                })
                .collectList()
                .then(this.deviceManagerInputPort.findAllDevices(tenant)
                        // ADR 0027: an enrolled device that has not set its kubeconfig yet has nothing to clean up.
                        // ADR 0085: a device in agent mode has neither apiserver nor kubeconfig; its cleanup goes through its commands.
                        .filter(d -> d.getTarget() instanceof KubernetesTarget && !graal.systems.system.DeviceModes.isAgent(d))
                        .filter(d -> deviceReachable(d, "clean-tenant " + tenant.getId()))
                        .flatMap(i -> {
                            KubernetesTarget target = (KubernetesTarget) i.getTarget();
                            return cleanOneTarget(tenant, target, confirmed)
                                    .timeout(this.targetCleanupTimeout)
                                    .onErrorResume(error -> {
                                        log.warn("clean-tenant {}: device {} ({}) skipped — {}", tenant.getId(), i.getId(), i.getName(),
                                                error instanceof java.util.concurrent.TimeoutException
                                                        ? "no response within " + this.targetCleanupTimeout.toSeconds() + " s" : String.valueOf(error.getMessage()));
                                        return Mono.empty();
                                    });
                        })
                        .collectList())
                .then();
    }

    /** The key of a cleanup candidate, for the memory of the periodic sweep: run {@code *} = the whole job. */
    static String orphanKey(Tenant tenant, String namespace, String jobId, String runId) {
        return tenant.getId() + "/" + namespace + "/" + jobId + "/" + (runId == null ? "*" : runId);
    }

    private Mono<Void> cleanOneTarget(Tenant tenant, KubernetesTarget target, java.util.function.Predicate<String> confirmed) {
        return this.kubernetesClientFactory.usingKubeClientWhen(target, kubernetesClient -> {
            java.time.Duration minAge = effectiveOrphanMinAge();
            // Review K2/K4, minor 2: the age is also measured by the time of the target's apiserver (Date header).
            return graal.systems.core.reactive.Blocking.call(() -> this.apiserverClock.apply(kubernetesClient))
                    .map(apiserverNow -> orphanNow(this.orphanClock.instant(), apiserverNow, minAge, tenant.getId()))
                    .flatMap(now -> cleanOneTarget(tenant, target, confirmed, kubernetesClient, minAge, now));
        });
    }

    private Mono<Void> cleanOneTarget(Tenant tenant, KubernetesTarget target, java.util.function.Predicate<String> confirmed,
                                      KubernetesClient kubernetesClient, java.time.Duration minAge, Instant now) {
            java.util.concurrent.atomic.AtomicInteger recent = new java.util.concurrent.atomic.AtomicInteger();

            // THIS TENANT's objects (tenant_id) carrying job_id and run_id: the runs namespace is shared by all
            // the tenants of a global infrastructure (security review of 2026-11-25: others' objects were deleted).
            // RECENT objects are ignored (security review of K4, 2026-11-25): those of a run whose row is not
            // committed yet. A run is only targeted by an object older than minAge; its recent objects go with it.
            Flux<KubernetesUtils.RunObject> resourcesWithLabels = Flux.just(this.namespaceUtils.getRunNamespace(tenant, target))
                    .flatMap(namespace -> this.kubernetesUtils.findResourcesWithLabels(kubernetesClient, namespace, tenant.getId()))
                    .filter(o -> {
                        if (o.youngerThan(minAge, now)) {
                            recent.incrementAndGet();
                            return false;
                        }
                        return true;
                    });

            // Group by Namespace and JobId
            Mono<Map<Tuple2<String, String>, Collection<String>>> jobsAndRuns = resourcesWithLabels.collectMultimap(
                    o -> Tuples.of(o.namespace(), o.jobId()), KubernetesUtils.RunObject::runId);
            return jobsAndRuns.flatMap(r -> {
                log.debug("Found {} jobs ({} object(s) younger than {} ignored)", r.size(), recent.get(), minAge);
                return Flux.fromIterable(r.entrySet())
                        .flatMap(e -> {
                            String jobId = e.getKey().getT2();
                            String namespace = e.getKey().getT1();
                            Collection<String> runIds = new LinkedHashSet<>(e.getValue());
                            log.debug("Checking job {}...", jobId);
                            return this.jobManagerInputPort.findJobByJobId(tenant, jobId)
                                    .flatMap(job -> checkRunsResources(kubernetesClient, tenant, namespace, job, runIds, confirmed))
                                    .switchIfEmpty(Mono.defer(() -> confirmed(confirmed, tenant, namespace, jobId, null)
                                            ? deleteJobResources(kubernetesClient, namespace, tenant, jobId) : Mono.empty()))
                                    // A failed job no longer stops the cleanup of the others (2026-11-24).
                                    .onErrorResume(error -> {
                                        log.warn("clean-tenant {}: job {} in {} not cleaned — {}", tenant.getId(), jobId, namespace, error.getMessage());
                                        return Mono.empty();
                                    });
                        }).then();
            });
    }

    /** The candidate passes {@code confirmed}; otherwise it is left at this pass, and said. */
    private static boolean confirmed(java.util.function.Predicate<String> confirmed, Tenant tenant, String namespace, String jobId, String runId) {
        if (confirmed.test(orphanKey(tenant, namespace, jobId, runId))) {
            return true;
        }
        log.info("clean-tenant {}: {} {} unknown in {} for the first time, deleted on the next pass if it still is",
                tenant.getId(), runId == null ? "job" : "run", runId == null ? jobId : jobId + "/" + runId, namespace);
        return false;
    }

    private Mono<Job> checkRunsResources(KubernetesClient kubernetesClient, Tenant tenant, String namespace, Job
            job, Collection<String> runIds, java.util.function.Predicate<String> confirmed) {
        log.debug("Job {} ({}) found, checking runs...", job.getName(), job.getId());
        return this.jobManagerInputPort.findRunsByJobId(tenant, job.getId())
                .map(JobRun::getId).collect(Collectors.toList())
                .flatMap(existingRunIds -> {
                    runIds.removeAll(existingRunIds);
                    return Flux
                            // flatMap, not map: the deletion Monos were never subscribed (review of 2026-09-28).
                            .fromStream(runIds.stream())
                            .filter(runId -> confirmed(confirmed, tenant, namespace, job.getId(), runId))
                            .flatMap(runId -> deleteRunResources(kubernetesClient, namespace, tenant, job, runId))
                            .then(Mono.just(job));
                });
    }

    /**
     * The objects of a job unknown to the tenant: bounded by {@code tenant_id} (security review of 2026-11-25). The
     * {@code job_id} alone also targeted the objects of another tenant of the shared namespace; the project of a
     * vanished job is not known here.
     */
    private Mono<Job> deleteJobResources(KubernetesClient kubernetesClient, String namespace, Tenant tenant, String jobId) {
        Map<String, String> labels = new HashMap<>();
        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
        labels.put(KubernetesUtils.JOB_ID, jobId);
        log.warn("Cleaning unreferenced JobId {} of tenant {}", jobId, tenant.getId());
        // No more `serviceAccounts().withName(<job>-sa).delete()` (2026-11-24): nothing creates that account anymore
        // (prepareJob, R2.3), the graal-scheduler Role does not grant its deletion — the 403, raised on the chain's
        // thread, stopped the clean-tenant cleanup before the job's objects, the ones DELETE /jobs leaves on an
        // unreachable target.
        return this.kubernetesUtils.deleteResourcesWithLabels(kubernetesClient, namespace, labels).then(Mono.empty());
    }

    /** The objects of an unknown run of a known job: bounded by {@code tenant_id} and, if known, {@code project_id}. */
    private Mono<Void> deleteRunResources(KubernetesClient kubernetesClient, String namespace, Tenant tenant, Job job, String
            runId) {
        Map<String, String> labels = new HashMap<>();
        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
        if (StringUtils.isNotBlank(job.getProjectId())) {
            labels.put(KubernetesUtils.PROJECT_ID, job.getProjectId());
        }
        labels.put(KubernetesUtils.JOB_ID, job.getId());
        labels.put(KubernetesUtils.RUN_ID, runId);
        log.warn("Cleaning unreferenced JobId/RunId {}/{} of tenant {}", job.getId(), runId, tenant.getId());
        return this.kubernetesUtils.deleteResourcesWithLabels(kubernetesClient, namespace, labels);
    }

    @Override
    public Mono<Void> updateStatus(Tenant tenant) {
        return Mono.<Void>fromRunnable(() -> {
//        this.jobManagerInputPort.findJobs(tenant,null)
//
//        for (Job job : jobs) {
//            try {
//                List<Run> runs = jobManagerInputPort.findRunsByJobId(job.getId()).getBody();
//                for (Run run : runs) {
//                    // Check status...
//                    String status = run.getStatus();
//                }
//            } catch (Exception e) {
//                log.error("Can not process job {}", job, e);
//            }
//        }
        }).subscribeOn(Schedulers.boundedElastic());
    }



    /**
     * The CONTAINER {@code securityContext} required by PSA {@code restricted} — the Java counterpart
     * of the {@code containerSecurityContext} macro of {@code templates/securitycontext.ftl}.
     *
     * <p>{@code allowPrivilegeEscalation} and {@code capabilities.drop} <strong>are not
     * inheritable from the pod</strong>: they must be set on every container AND every
     * init container. The FreeMarker templates have done so since S3; the <strong>five</strong>
     * containers built HERE, in Java, did not — so they also escaped
     * {@code TemplateComplianceTest}, which only reads the templates.</p>
     *
     * <p>Measurement of 2026-09-26 on k3d, launching the demo job (which pulls its code from
     * S3, hence goes through the {@code prepare-s3} init container):</p>
     * <pre>
     *   Warning FailedCreate  pods "…-job-bc629" is forbidden: violates PodSecurity
     *   "restricted:latest": allowPrivilegeEscalation != false (container "prepare-s3" must set
     *   securityContext.allowPrivilegeEscalation=false), unrestricted capabilities (container
     *   "prepare-s3" must set securityContext.capabilities.drop=["ALL"])
     * </pre>
     * <p>The Job stayed {@code Running} <strong>without any pod</strong>, and the run stayed
     * {@code running} forever: nothing in the API said why. This is act 4 of the
     * demo. Invisible until then because the smoke run has no S3 library and
     * therefore no init container.</p>
     */
    static SecurityContext restrictedContainerSecurityContext() {
        return new SecurityContextBuilder()
                .withAllowPrivilegeEscalation(false)
                .withPrivileged(false)
                .withCapabilities(new CapabilitiesBuilder().withDrop("ALL").build())
                .withSeccompProfile(new SeccompProfileBuilder().withType("RuntimeDefault").build())
                .build();
    }
}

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
     * Octets lus au plus par conteneur et par lecture du journal, depuis le curseur : la lecture
     * suivante reprend où celle-ci s'arrête.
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
     * L'URL PUBLIQUE de Keycloak, seule rendue à un cluster du locataire (contre-revue du 2026-10-24, I) : un
     * device fiable y obtient le jeton de son identité ; l'adresse interne ne quitte pas la plateforme.
     */
    @Value("${keycloak.auth-endpoint:}")
    private String authEndpointPublic;

    @Value("${ingress.namespace}")
    private String ingressNamespace;

    @Value("${platform.docker-config-json}")
    private String dockerConfigJson;

    /**
     * Le Job d'un run naît suspendu et ne reprend qu'une fois ses Secrets posés ({@link RunJobSuspension}). Faux
     * par défaut : la reprise demande le verbe {@code patch} sur {@code jobs} au Role {@code graal-scheduler}.
     */
    @Setter
    @Value("${" + RunJobSuspension.PROPERTY + ":false}")
    private boolean suspendUntilSecrets;


    /**

     * ServiceAccount des pods de job, fourni par la plateforme. Voir {@link #prepareServiceAccount}.

     */

    @Setter
    @Value("${graal.run.service-account:graal-runner}")
    private String runnerServiceAccount;

    /**
     * La table type → image (S6, ADR 0016). Injecté par CHAMP, pas par le constructeur : les tests
     * du module construisent l'adaptateur avec ses 15 arguments positionnels, et un 16e les ferait
     * tous échouer à la compilation. Le défaut (AUCUNE image, DP-1) ne sert qu'à ces constructions
     * manuelles ; dans l'application, Spring pose le bean, donc la configuration du chart.
     */
    @Setter
    @Autowired
    private RuntimeImageResolver runtimeImageResolver = RuntimeImageResolver.empty();

    /**
     * L'URL de l'API telle qu'un pod de {@code graal-run} la joint ({@code GRAAL_API_INTERNAL_URL}).
     * Vide ⇒ les métadonnées du locataire ({@code api-endpoint-internal} puis {@code api-endpoint}),
     * c'est-à-dire le legacy — qui ne les a jamais posées pour {@code graal-admin}.
     */
    @Setter
    @Value("${graal.api.internal-url:}")
    private String apiInternalUrl;

    /**
     * ADR 0114, lot K2 (PR 3) : la politique de destination des KDC d'un realm DÉCLARÉ ({@link KerberosRealmEgress}) —
     * celle de graal-api ({@code graal.connections.allowed-cidrs}, vide par défaut : aucune adresse privée).
     */
    @Setter
    @Value("${graal.connections.allowed-cidrs:}")
    private String connectionsAllowedCidrs;

    /** Revue K2/K4 (mineur 4) : les CIDR du cluster qu'aucun KDC d'un realm déclaré ne vise ({@code KerberosKdcs#clusterAddresses}). */
    @Setter
    @Value("${graal.kerberos.cluster-cidrs:}")
    private String kerberosClusterCidrs;

    /** F9.8 (ADR 0053) : variables OTEL_* du conteneur principal. Absent (tests construits à la main) : rien. */
    @Autowired(required = false)
    private RunTelemetry runTelemetry;

    /**
     * Le suivi des runs. Injecté de façon OPTIONNELLE et par champ : les tests du module construisent
     * l'adaptateur avec ses 15 arguments positionnels, et le watcher n'a pas de sens sans contexte
     * Spring. Voir {@link RunEventWatcher#ensureWatched} pour ce que son absence coûtait.
     */
    @Setter
    @Autowired(required = false)
    private RunEventWatcher runEventWatcher;

    /**
     * Les identifiants S3 d'un run low-code, pris dans le secret du bucket (fix/lowcode-definition,
     * 2026-09-29). Par champ et paresseux, pour la même raison que {@link #runtimeImageResolver} (les
     * tests construisent l'adaptateur à la main) et parce que les buckets dépendent, de loin, de
     * l'ordonnanceur. Absent : un DAG qui lit S3 ne reçoit aucun identifiant et son run échoue au
     * premier accès.
     */
    @Setter
    @Lazy
    @Autowired(required = false)
    private LowCodeS3Credentials lowCodeS3Credentials;

    /** Pont YARN, mode réparti (ADR 0054, phase 2) : clé des jetons (dérivations par application) et réglages. */
    @Value("${graal.yarn.token-key:}")
    private String yarnTokenKey;
    @Value("${graal.yarn.nodes-url:http://graal-yarn-bridge:8031}")
    private String yarnNodesUrl;
    @Value("${graal.yarn.scheduler-address:graal-yarn-bridge:8030}")
    private String yarnSchedulerAddress;

    /**
     * Les secrets que référence un DAG low-code ({@code ${secret:<id>}}, dette 34). Par champ et
     * paresseux, comme {@link #lowCodeS3Credentials}. Absent : un DAG qui en référence ne reçoit
     * rien et son run échoue à la première lecture de la variable.
     */
    @Setter
    @Lazy
    @Autowired(required = false)
    private LowCodeSecrets lowCodeSecrets;

    /** Ouvre le mot de passe git scellé d'un job sas (SasGitPasswords) pour le Secret du run. Injecté par setter (ModularityTest refuse un champ injecté). */
    private graal.systems.core.adapter.TenantSecretStore secretStore;

    @Autowired(required = false)
    public void setSecretStore(graal.systems.core.adapter.TenantSecretStore secretStore) {
        this.secretStore = secretStore;
    }

    /**
     * ADR 0101 : les identifiants TEMPORAIRES d'un run (bibliothèques, staging hadoop) à la place des clés permanentes
     * du locataire. Coupé par défaut (et pour les tests qui construisent l'adaptateur à la main). Injecté par setter.
     */
    private graal.systems.core.storage.sts.RunStorageCredentials runStorageCredentials =
            graal.systems.core.storage.sts.RunStorageCredentials.disabled();

    @Autowired(required = false)
    public void setRunStorageCredentials(graal.systems.core.storage.sts.RunStorageCredentials runStorageCredentials) {
        this.runStorageCredentials = runStorageCredentials == null
                ? graal.systems.core.storage.sts.RunStorageCredentials.disabled() : runStorageCredentials;
    }

    /** Sqoop clé en main (2026-10-19) : la connexion de données d'un job apachesqoop ({@code connection_id}). Injectée par setter (ModularityTest). */
    private SqoopConnections sqoopConnections;

    @Lazy
    @Autowired(required = false)
    public void setSqoopConnections(SqoopConnections sqoopConnections) {
        this.sqoopConnections = sqoopConnections;
    }

    /** ADR 0109 : les connexions LIÉES au job ({@code options.connection_bindings}), en variables du conteneur principal. */
    private ConnectionBindings connectionBindings;

    @Lazy
    @Autowired(required = false)
    public void setConnectionBindings(ConnectionBindings connectionBindings) {
        this.connectionBindings = connectionBindings;
    }

    /** HDFS kerbérisé (ADR 0105, lot H1) : la keytab d'une connexion citée par le job, pour l'init-container kinit. */
    private KerberosConnections kerberosConnections;

    @Lazy
    @Autowired(required = false)
    public void setKerberosConnections(KerberosConnections kerberosConnections) {
        this.kerberosConnections = kerberosConnections;
    }

    /** Le métastore Hive cité par un job Spark (ADR 0106, lot H2d) : la configuration de spark_catalog. */
    private HiveMetastoreConnections hiveMetastoreConnections;

    @Lazy
    @Autowired(required = false)
    public void setHiveMetastoreConnections(HiveMetastoreConnections hiveMetastoreConnections) {
        this.hiveMetastoreConnections = hiveMetastoreConnections;
    }

    /** Les sources d'un run hadoop-assess (ADR 0105, lot H6). Injectées par setter (ModularityTest). */
    private HadoopAssessSources hadoopAssessSources;

    @Lazy
    @Autowired(required = false)
    public void setHadoopAssessSources(HadoopAssessSources hadoopAssessSources) {
        this.hadoopAssessSources = hadoopAssessSources;
    }

    /** Le modèle d'un run iceberg-migration (ADR 0105, lot H4). Injecté par setter (ModularityTest). */
    private IcebergMigrationSources icebergMigrationSources;

    @Lazy
    @Autowired(required = false)
    public void setIcebergMigrationSources(IcebergMigrationSources icebergMigrationSources) {
        this.icebergMigrationSources = icebergMigrationSources;
    }

    /** Le plan d'un run hdfs-copy (ADR 0105, lot H3). Injecté par setter (ModularityTest). */
    private HdfsCopySources hdfsCopySources;

    @Lazy
    @Autowired(required = false)
    public void setHdfsCopySources(HdfsCopySources hdfsCopySources) {
        this.hdfsCopySources = hdfsCopySources;
    }

    /** Le modèle d'un run compare (ADR 0105, lot H8). Injecté par setter (ModularityTest). */
    private CompareSources compareSources;

    @Lazy
    @Autowired(required = false)
    public void setCompareSources(CompareSources compareSources) {
        this.compareSources = compareSources;
    }

    /** Le modèle d'un run kafka-mirror (ADR 0105, lot H10). Injecté par setter (ModularityTest). */
    private KafkaMirrorSources kafkaMirrorSources;

    @Lazy
    @Autowired(required = false)
    public void setKafkaMirrorSources(KafkaMirrorSources kafkaMirrorSources) {
        this.kafkaMirrorSources = kafkaMirrorSources;
    }

    /** La dernière valeur d'un import Sqoop incrémental (ADR 0105, lot H7). Injectée par setter. */
    private SqoopIncremental sqoopIncremental;

    @Lazy
    @Autowired(required = false)
    public void setSqoopIncremental(SqoopIncremental sqoopIncremental) {
        this.sqoopIncremental = sqoopIncremental;
    }

    /**
     * Les services locaux d'un appareil (ADR 0027). Par CHAMP, pour la même raison que
     * {@link #runtimeImageResolver} : les tests construisent l'adaptateur avec ses 15 arguments.
     */
    @Setter
    @Autowired
    private DeviceLocalServices deviceLocalServices = DeviceLocalServices.defaults();

    /**
     * La NetworkPolicy par run (ADR 0019). Injectée par CHAMP pour la même raison que
     * {@link #runtimeImageResolver} : les tests construisent l'adaptateur avec ses 15 arguments.
     */
    @Setter
    @Autowired
    private RunNetworkPolicies runNetworkPolicies = RunNetworkPolicies.defaults();

    /**
     * L'identifiant de registre du locataire (lot L1, ADR 0083 §1) : par champ et paresseux, comme
     * {@link #lowCodeSecrets}. Absent : aucune image privée n'est tirable.
     */
    @Setter
    @Lazy
    @Autowired(required = false)
    private RegistryPullSecret registryPullSecret;

    /**
     * ADR 0097 : la construction d'image de runtime du locataire ({@code graal.runtime.build.*}). Par champ : les
     * tests construisent l'adaptateur avec ses arguments positionnels.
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

    /** Les connexions du projet (lot L1, ADR 0083 §2) : seules à ouvrir l'egress d'un job non low-code. */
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
    /** Clés du Secret du run (R0.3) : ce que les init-containers lisaient en clair dans leur spec. */
    static final String RUN_CREDENTIALS_IDENTITY_ID = "GRAAL_IDENTITY_ID";
    static final String RUN_CREDENTIALS_IDENTITY_SECRET = "GRAAL_IDENTITY_SECRET";
    /**
     * SEC-4 (2026-10-06) : les identifiants du stockage de métriques de l'infrastructure, lus par le sidecar
     * {@code metrics} ({@code metrics.yaml.ftl}) par {@code secretKeyRef}. Ils étaient écrits en clair dans
     * sa ligne de commande : visibles dans la spec du pod, {@code kubectl get pod -o yaml} et {@code ps}.
     */
    static final String RUN_CREDENTIALS_METRICS_USERNAME = "GRAAL_METRICS_USERNAME";
    static final String RUN_CREDENTIALS_METRICS_PASSWORD = "GRAAL_METRICS_PASSWORD";
    static final String RUN_CREDENTIALS_S3_ACCESS_KEY = "AWS_ACCESS_KEY_ID";
    static final String RUN_CREDENTIALS_S3_SECRET_KEY = "AWS_SECRET_ACCESS_KEY";
    /** ADR 0101 : le jeton de session des identifiants temporaires (lu par {@code prepare-s3}, aws-cli). */
    static final String RUN_CREDENTIALS_S3_SESSION_TOKEN = "AWS_SESSION_TOKEN";
    /** Le modèle : les entrées du Secret du run qui portent des identifiants TEMPORAIRES du stockage (ADR 0101). */
    static final String RUN_SECRET_STORAGE = "runSecretStorage";
    /** Le modèle : vrai quand {@code prepare-s3} reçoit des identifiants temporaires (jeton de session, pas de liste). */
    static final String RUN_STORAGE_SESSION = "runStorageSession";
    /** Migration de base (job database-migration) : le mot de passe de la base cible, et celui du dépôt git. */
    static final String RUN_CREDENTIALS_DATABASE_PASSWORD = "GRAAL_DATABASE_PASSWORD";
    static final String RUN_CREDENTIALS_GIT_PASSWORD = "GRAAL_GIT_PASSWORD";
    /** Entrées supplémentaires du Secret du run posées par un preRun (modèle FreeMarker, jamais rendu). */
    static final String RUN_SECRET_EXTRA = "runSecretExtra";
    /** Comme {@link #RUN_SECRET_EXTRA}, mais crée le Secret du run à elles seules (sans identité ni bibliothèque). */
    static final String RUN_SECRET_ALWAYS = "runSecretAlways";
    /** ADR 0114, K4 : l'image du conteneur principal du test d'une connexion kerbérisée (client du geste). */
    static final String CONNECTION_PROBE_IMAGE = "connectionProbeImage";

    /**
     * Un Secret PAR RUN ({@code <key>-run-credentials}) qui porte l'identité du job et, si le run a
     * une bibliothèque S3, les identifiants S3 des bibliothèques. Avant (constaté le 2026-09-28) : le
     * secret client de l'identité était écrit dans les {@code args} de {@code pull-secrets-and-files}
     * et de {@code low-code}, les identifiants S3 en {@code env} littéral de {@code prepare-s3}.
     *
     * <p><strong>Durée de vie = celle de l'objet qui porte les pods.</strong> Le Secret est créé APRÈS
     * le Job (ou le Deployment, le TFJob…) avec une {@code ownerReference} vers lui : le ramasse-
     * miettes de Kubernetes le supprime avec son propriétaire (TTL du Job, kill, suppression), sans
     * autre verbe que {@code create}. La première version le créait AVANT, sans propriétaire : il
     * survivait à tout (revue sécurité du 2026-09-28, deux Secrets encore là 3 h 30 après leur run).
     * Le kubelet réessaie le démarrage du pod tant que le Secret n'existe pas encore (quelques
     * secondes : {@code CreateContainerConfigError} transitoire).</p>
     */
    static void createRunCredentialsSecret(KubernetesClient kubernetesClient, Tenant tenant, Job job, JobRun jobRun, Identity identity, List<ResolvedLibrary> libraries, String namespace, String key, HasMetadata owner) {
        createRunCredentialsSecret(kubernetesClient, tenant, job, jobRun, identity, libraries, namespace, key, owner, Map.of());
    }

    /**
     * @param extra entrées supplémentaires : les identifiants S3 d'un run low-code
     *              ({@link #lowCodeS3SecretData}), seulement si l'identité est là — sans elle, pas de
     *              nom de Secret dans le rendu, donc personne pour les lire.
     */
    static void createRunCredentialsSecret(KubernetesClient kubernetesClient, Tenant tenant, Job job, JobRun jobRun, Identity identity, List<ResolvedLibrary> libraries, String namespace, String key, HasMetadata owner, Map<String, String> extra) {
        createRunCredentialsSecret(kubernetesClient, tenant, job, jobRun, identity, libraries, namespace, key, owner, extra, Map.of());
    }

    /**
     * @param always entrées qui créent le Secret à elles seules : les identifiants du stockage de métriques
     *               ({@link #metricsCredentials}), que le sidecar {@code metrics} lit quel que soit le run.
     */
    static void createRunCredentialsSecret(KubernetesClient kubernetesClient, Tenant tenant, Job job, JobRun jobRun, Identity identity, List<ResolvedLibrary> libraries, String namespace, String key, HasMetadata owner, Map<String, String> extra, Map<String, String> always) {
        createRunCredentialsSecret(kubernetesClient, tenant, job, jobRun, identity, libraries, namespace, key, owner, extra, always, null);
    }

    /**
     * @param sts les identifiants TEMPORAIRES du run (ADR 0101) : ils remplacent les clés permanentes des bibliothèques ;
     *            {@code null} = comportement d'avant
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
        // `create` seul : un nom unique par run, et le Role n'accorde pas `update` sur les secrets.
        kubernetesClient.secrets().inNamespace(namespace).resource(secret).create();
    }

    static String runCredentialsSecretName(String key) {
        return key + "-run-credentials";
    }

    /** Le nom du Secret du run s'il en aura un, sinon {@code null} (les gabarits gardent alors l'ancien rendu). */
    static String runCredentialsSecret(Tenant tenant, Identity identity, List<ResolvedLibrary> libraries, String key) {
        return runCredentials(tenant, identity, libraries).isEmpty() ? null : runCredentialsSecretName(key);
    }

    /**
     * Les identifiants du stockage de métriques de l'infrastructure (ou du device) du run, pour le Secret du
     * run ; vide s'ils ne sont pas tous les deux posés. SEC-4 (2026-10-06).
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
     * Comme {@link #runCredentials(Tenant, Identity, List)} ; avec {@code sts} (ADR 0101), les trois entrées S3 sont
     * les identifiants TEMPORAIRES du run (bornés aux objets des bibliothèques, en lecture) et plus jamais les clés
     * permanentes du locataire.
     */
    static Map<String, String> runCredentials(Tenant tenant, Identity identity, List<ResolvedLibrary> libraries,
                                              graal.systems.core.storage.sts.TemporaryCredentials sts) {
        Map<String, String> data = new LinkedHashMap<>();
        if (identity != null && identity.getId() != null && identity.getSecret() != null) {
            data.put(RUN_CREDENTIALS_IDENTITY_ID, identity.getId());
            data.put(RUN_CREDENTIALS_IDENTITY_SECRET, identity.getSecret());
        }
        // Les clés S3 seulement si `prepare-s3` existera, c'est-à-dire s'il y a une FileLibrary :
        // sinon un Secret par run porterait pour rien les identifiants du stockage du locataire.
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
     * Les identifiants S3 d'un run low-code ({@link LowCodeS3Credentials}), d'une application du pont YARN, ou d'un
     * run Hadoop / Sqoop qui nomme un {@code s3a://<bucket>} ({@link HadoopS3Access}) ; vide pour tout autre job.
     */
    private Mono<Optional<LowCodeS3Credentials.Resolved>> lowCodeS3(Tenant tenant, Job job, JobRun jobRun) {
        if (this.lowCodeS3Credentials != null && job.getLabels() != null
                && StringUtils.isNotBlank(job.getLabels().get(graal.systems.system.yarn.YarnApplications.LABEL_BUCKET))
                && StringUtils.isNotBlank(job.getLabels().get(graal.systems.system.yarn.YarnApplications.LABEL_BRIDGE))) {
            // Pont YARN (ADR 0054) : le run lit le staging et les données de l'application, et écrit sa sortie,
            // dans le bucket du pont — mêmes règles que le low-code (identité du job, label du projet). Le job du pont se
            // reconnaît à ses LABELS : `bridgeId` n'est pas une colonne de `job`, il est nul pour un job relu en base
            // (sur dev le 2026-10-23, l'ApplicationMaster n'avait aucune clé : « No AWS Credentials provided »).
            return this.lowCodeS3Credentials.resolveNamed(tenant, job,
                    job.getLabels().get(graal.systems.system.yarn.YarnApplications.LABEL_BUCKET), true);
        }
        if (this.lowCodeS3Credentials != null && HadoopS3Access.applies(job.getOptions())) {
            // apachehadoop, apachemapreduce, apachesqoop : le bucket nommé en s3a:// par le job ou son run, aux
            // règles du low-code (identité du job, label du projet), en lecture-écriture ; ses propriétés S3A
            // validées ICI, avant tout objet Kubernetes (400 plutôt qu'un run à moitié créé).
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
            // sas : le bucket de `output` et des LIBNAME S3 sans clés (SasRunModel#bucket), mêmes règles, avant tout objet.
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

    /** La connexion d'un job Sqoop ({@link SqoopConnections}), vide pour tout autre job. */
    private Mono<Optional<SqoopConnections.Resolved>> sqoopConnection(Tenant tenant, Job job, JobRun jobRun) {
        if (this.sqoopConnections == null || !(job.getOptions() instanceof SqoopOptions)) {
            return Mono.just(Optional.empty());
        }
        return this.sqoopConnections.resolve(tenant, job, jobRun);
    }

    /**
     * Les connexions LIÉES au job ({@link ConnectionBindings}, ADR 0109), résolues AVANT tout le reste : un refus (identité
     * sans droit, connexion d'un autre projet, device) ne laisse rien derrière et ne dépend pas de la cible. Sans
     * résolveur (adaptateur construit à la main) : un job qui lie des connexions est refusé, jamais lancé sans elles.
     */
    private Mono<ConnectionBindings.Resolved> connectionBindings(Tenant tenant, Job job, JobRun jobRun) {
        // ADR 0120 §4 : les connexions de magasin géré que cite un DAG low-code sont LIÉES implicitement, après les
        // liaisons explicites (préfixes LOWCODE_CONN_*, réservés : aucune liaison explicite ne les prend).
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

    /** La connexion kerbérisée du job ({@link KerberosConnections}), vide sinon ; le test d'une connexion : lot K4. */
    private Mono<Optional<KerberosConnections.Resolved>> kerberosConnection(Tenant tenant, Job job, JobRun jobRun,
                                                                           Optional<graal.systems.system.ConnectionTestRuns.Launch> connectionTest) {
        if (this.kerberosConnections == null) {
            return Mono.just(Optional.empty());
        }
        // ADR 0114, lot K3 : la cible du run d'abord (fiable ou non, infrastructure de l'identité) — une keytab qui PART de
        // graal est refusée vers un cluster non fiable AVANT toute lecture de secret ; un Secret du cluster du client passe.
        if (job.getOptions() == null || job.getOptions().getConnections() == null || job.getOptions().getConnections().isEmpty()) {
            return Mono.just(Optional.empty());
        }
        return getTarget(tenant, jobRun.getInfrastructureId(), jobRun.getDeviceId())
                .map(target -> Optional.<WithTargetAndMetadata>of(target))
                .defaultIfEmpty(Optional.empty())
                .flatMap(target -> this.kerberosConnections.resolve(tenant, job, jobRun, connectionTest, target.orElse(null)));
    }

    /**
     * Le modèle des gabarits d'un job de PLATEFORME (ADR 0105) : la configuration d'une évaluation Hadoop
     * ({@link HadoopAssessSources}, H6) ou le plan d'une copie HDFS ({@link HdfsCopySources}, H3) ; vide sinon.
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

    /** La configuration Spark du métastore Hive et du HDFS kerbérisé cités ({@link HiveMetastoreConnections}), vide sinon. */
    private Mono<Map<String, String>> hiveMetastoreConf(Tenant tenant, Job job) {
        if (this.hiveMetastoreConnections == null) {
            return Mono.just(Map.of());
        }
        return this.hiveMetastoreConnections.sparkConf(tenant, job);
    }

    /** Les secrets référencés par le DAG low-code ({@link LowCodeSecrets}), vide pour tout autre job. */
    private Mono<LowCodeSecrets.Resolved> lowCodeSecrets(Tenant tenant, Job job, JobRun jobRun) {
        if (!(job.getOptions() instanceof LowCodeOptions) || this.lowCodeSecrets == null) {
            return Mono.just(LowCodeSecrets.Resolved.NONE);
        }
        return this.lowCodeSecrets.resolve(tenant, job, jobRun);
    }

    /** Les destinations des connexions que le job cite ({@code options.connections}) ; 501 sans Cilium pour une {@code http}. */
    private Mono<RunConnections.Destinations> runConnections(Tenant tenant, Job job) {
        // ADR 0109 : une connexion LIÉE ouvre la sortie réseau comme une connexion citée.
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

    /** L'identifiant de registre dont ce run a besoin ({@link RegistryPullSecret}), vide pour une image publique. */
    private Mono<Optional<RegistryPullSecret.Auth>> registryAuth(Tenant tenant, Job job) {
        if (this.registryPullSecret == null) {
            return Mono.just(Optional.empty());
        }
        return this.registryPullSecret.resolve(tenant, job, runtimeImageOf(job));
    }

    /**
     * L'image de la TABLE des runtimes pour ce job, {@code null} s'il nomme la sienne ({@code docker_image},
     * job docker) : seule la première peut recevoir l'identifiant de la plateforme ({@link RegistryPullSecret}).
     * Une résolution impossible rend {@code null} ici : le rendu du gabarit la refusera avec son code.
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

    /** Les entrées du Secret du run pour ces identifiants : deux clés, jamais l'endpoint (pas un secret). */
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
     * @param session vrai quand le Secret du run porte des identifiants TEMPORAIRES (ADR 0101) : {@code prepare-s3} lit
     *                aussi {@code AWS_SESSION_TOKEN}, et ne liste plus le bucket entier (la politique de session ne
     *                donne que les objets nommés — une liste serait refusée, et c'était une fuite des noms des
     *                bibliothèques des autres projets dans le journal du run)
     */
    static List<Container> getInitContainers(Tenant tenant, List<ResolvedLibrary> libraries, String toolboxImage, String credentialsSecret, boolean session) {
        Map<? extends Class<? extends Library>, List<ResolvedLibrary>> collect = libraries.stream()
                .collect(Collectors.groupingBy(l -> l.getLibrary().getClass()));

        List<Container> containers = collect.entrySet().stream()
                .filter(e -> e.getKey().equals(FileLibrary.class)) // TODO filter
                .map(e -> {
                    if (e.getKey().equals(FileLibrary.class)) {
                        // Un locataire sans stockage de bibliothèques ne peut pas fournir le fichier : une
                        // erreur nommée, comme POST /libraries, plutôt qu'une NPE en 500 anonyme.
                        Object storageType = tenant.getMetadata() == null ? null : tenant.getMetadata().any().get("libraries-blob-storage-type");
                        if (storageType == null) {
                            throw StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
                        }
                        String objectStorageType = storageType.toString();
                        if ("s3".equals(objectStorageType)) {
                            // 2026-10-03 : 400 nommé au lieu d'un 500 (NPE) pour un locataire sans stockage.
                            String accessKeyId = graal.systems.core.TenantStorage.require(tenant.getMetadata(), "libraries-blob-storage-access-id");
                            String accessKeySecret = graal.systems.core.TenantStorage.require(tenant.getMetadata(), "libraries-blob-storage-access-secret");
                            String region = graal.systems.core.TenantStorage.require(tenant.getMetadata(), "libraries-blob-storage-region");
                            String bucket = graal.systems.core.TenantStorage.require(tenant.getMetadata(), "libraries-blob-storage-bucket");
                            String endpoint = java.util.Objects.requireNonNullElse(graal.systems.core.TenantStorage.endpoint(tenant.getMetadata(), "libraries"), "");
//                                Boolean pathStyleAccess = Boolean.valueOf(tenant.getMetadata().any().getOrDefault("libraries-blob-storage-path-style-access", "false").toString()); // TODO

                            // Plus de `--debug` sur `aws` : il journalisait chaque requête signée (clé
                            // d'accès, en-têtes) dans les logs du pod (2026-09-28). ⚠️ Les identifiants
                            // restent en `env` LITTÉRAL dans la spec du pod — à passer par un Secret du
                            // run (dette 28, partie plateforme).
                            List<ResolvedLibrary> bm = e.getValue();
                            List<EnvVar> env = new ArrayList<>(List.of(
                                    // R0.3 : par le Secret du run quand il existe ; en clair
                                    // seulement pour les flux qui ne passent pas par run().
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
                                // ADR 0101 : identifiants temporaires — aws-cli lit le jeton de session.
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
     * SEC-5 (2026-10-06) : plus aucune commande de debug n'est écrite dans les métadonnées du job (la
     * clé {@code debugCommands} était recopiée telle quelle dans le script, et la métadonnée vient de
     * l'appelant). Les blocs de debug sont FIXES, dans {@code debug.sh.ftl}, choisis par la clé
     * {@code debug}. Ne reste ici que le réglage de Spark pour {@code azure}.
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
     * Construction d'image de runtime : coupée, 501 {@code feature_disabled} (dette 53, 2026-10-03).
     * Rendait {@code job.yaml.ftl} en type {@code runtime} (init {@code ubuntu:xenial} + kaniko,
     * images hors Harbor) après avoir créé un PVC de 20 Gi, sans jamais créer le Job. La branche
     * {@code runtime} des gabarits est retirée ; le domaine ({@code RuntimeManager}) n'appelle plus ici.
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
        // Plus de CronJob Kubernetes (R2.3, ADR 0018) : un job planifié l'est par le planificateur
        // INTERNE (`scheduler.planning.JobPlanner`), qui crée des runs normaux. Le CronJob créé ici
        // rendait `batch/v1beta1`, supprimé de l'API depuis Kubernetes 1.25, et visait un compte de
        // service `<job>-sa` que plus rien ne crée.
        return Mono.just(job);
    }

    /**
     * L'identité du job est OPTIONNELLE pour un run.
     *
     * <p>Avant : {@code Mono.zip(findIdentityById(job.identityId), …)} — pour un job sans
     * {@code identity_id}, l'adaptateur IAM rend un {@code Mono} vide, le {@code zip} aussi, et le run
     * se terminait <strong>sans créer de Job et sans erreur</strong> : une ligne en base à
     * {@code unknown}, et rien dans le cluster. Un job {@code print("ok")} n'a rien à demander à l'API ;
     * l'identité (client Keycloak du realm du locataire) ne sert qu'aux init-containers qui la
     * rappellent (fichiers, secrets, jeton Hive), rendus seulement si elle existe.</p>
     *
     * <p>Un {@code identity_id} posé mais introuvable, lui, est une erreur franche.</p>
     */
    private Mono<Optional<Identity>> findOptionalIdentity(Tenant tenant, Job job) {
        if (StringUtils.isBlank(job.getIdentityId())) {
            return Mono.just(Optional.empty());
        }
        return this.identityRepositoryAdapter.findIdentityById(tenant, job.getIdentityId())
                .map(Optional::of)
                .switchIfEmpty(Mono.error(() -> new IllegalStateException(
                        "Identité " + job.getIdentityId() + " introuvable pour le job " + job.getId())));
    }

    private Mono<? extends WithTargetAndMetadata> getTarget(Tenant tenant, String infrastructureId, String deviceId) {
        if (StringUtils.isNotBlank(infrastructureId)) {
            return this.infrastructureManagerInputPort.findInfrastructureById(tenant, infrastructureId);
        } else if (StringUtils.isNotBlank(deviceId)) {
            return this.deviceManagerInputPort.findDeviceById(tenant, deviceId);
        } else {
            // Même règle que dans JobManager : un paramètre manquant se NOMME (400), il ne se
            // devine pas dans le journal du serveur.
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

                    // ADR 0048 : TensorFlow, PyTorch, XGBoost et MXNet tournent sans opérateur Kubeflow
                    // (Job indexé + Service headless, créés par graal) : disponibles partout. MPI n'a
                    // pas de chemin.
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

    /** Le span {@code graal.trace.k8s.run.submit} ; facultatif (tests construits à la main : aucun span). */
    @Setter
    @Autowired(required = false)
    private io.micrometer.observation.ObservationRegistry observationRegistry = io.micrometer.observation.ObservationRegistry.NOOP;

    /**
     * La soumission d'un run à Kubernetes, observée : type de job en attribut faible cardinalité, run et
     * locataire en attributs du span. Le {@code TRACEPARENT} du pod (RunTelemetry) est celui de CE span.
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

    /** Le test d'une connexion (ADR 0071, addendum du 2026-11-04) arrive par le contexte Reactor, jamais par le job. */
    private Mono<JobRun> submit(Tenant tenant, Job job, JobRun jobRun, List<FirewallRule> firewallRules) {
        return Mono.deferContextual(ctx -> submit(tenant, job, jobRun, firewallRules,
                ctx.<graal.systems.system.ConnectionTestRuns.Launch>getOrEmpty(graal.systems.system.ConnectionTestRuns.Launch.class)));
    }

    @SneakyThrows
    private Mono<JobRun> submit(Tenant tenant, Job job, JobRun jobRun, List<FirewallRule> firewallRules,
                                Optional<graal.systems.system.ConnectionTestRuns.Launch> connectionTest) {
        if (connectionTest.isPresent() && !(graal.systems.system.ConnectionTestRuns.isTestJob(job) && job.getOptions() instanceof PythonOptions)) {
            // Seconde barrière : JobManager a déjà remplacé le job du test par sa forme canonique.
            return Mono.error(StandardErrorCodes.JOB_INVALID.wrapAsException(graal.systems.system.ConnectionTestRuns.NOT_A_PUBLIC_JOB));
        }
        if (job.getOptions() instanceof HadoopOptions) {
            // Type hadoop brut coupé (2026-11-03) : avant tout identifiant — l'appel STS du staging partait,
            // puis Kyverno refusait l'init fetch-job-xml (amazon/aws-cli, hors Harbor).
            return Mono.error(new FeatureDisabledException(HadoopOptions.FEATURE));
        }
        if (job.getOptions() instanceof LowCodeOptions) {
            // Avant toute remise de clé ou de secret (LowCodeS3Credentials, LowCodeSecrets, qui lisent
            // l'identité du job) : celle-ci doit être celle figée au lancement du run.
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
                        // Mono.zip s'arrête à huit sources : l'auth du registre (lot L1), la connexion Sqoop
                        // (clé en main), la connexion kerbérisée (ADR 0105, H1), le métastore Hive (ADR 0106, H2d) et
                        // le modèle des jobs de plateforme (évaluation H6, copie HDFS H3) partagent la huitième.
                        Mono.zip(registryAuth(tenant, job), sqoopConnection(tenant, job, jobRun), kerberosConnection(tenant, job, jobRun, connectionTest),
                                hiveMetastoreConf(tenant, job), platformJobModel(tenant, job))
                )
                // Tout ce qui suit parle à l'apiserver de la cible (fabric8, BLOQUANT). Sans ce
                // publishOn, le zip rendait la main sur le fil R2DBC (reactor-tcp-nio-*) et le
                // subscribeOn final n'y changeait rien : mesuré le 2026-09-30 dans le journal d'un
                // run sur device (« [ctor-tcp-nio-17] DeviceLocalServices »).
                .publishOn(Schedulers.boundedElastic())
                .flatMap(t4 -> {
                    WithTargetAndMetadata withTargetAndMetadata = t4.getT2();
                    Identity identity = t4.getT1().orElse(null);
                    Map<String, InstanceType> instanceTypes = t4.getT3();
                    KubernetesTarget target = (KubernetesTarget) withTargetAndMetadata.getTarget();
                    List<ResolvedLibrary> resolvedLibraries = t4.getT4();
                    // fix/lowcode-definition : les clés S3 du DAG low-code, pour le Secret du run.
                    // ADR 0025 « cluster externe » / ADR 0027 : les clés RGW du locataire (bibliothèques,
                    // S3 low-code) ne partent JAMAIS vers le cluster d'un device, même fiable.
                    // JobManager refuse déjà ces runs ; ceci est la seconde barrière.
                    boolean onDevice = withTargetAndMetadata instanceof Device;
                    // Revue du 2026-10-24 (ADR 0025) : un cluster contrôlé par le locataire — device, ou infrastructure
                    // dont la cible a été écrite par un administrateur de locataire (`trusted` faux).
                    boolean untrustedCluster = graal.systems.system.UntrustedClusters.isUntrusted(withTargetAndMetadata);
                    Infrastructure untrustedInfrastructure = withTargetAndMetadata instanceof Infrastructure infrastructure
                            && !infrastructure.isTrusted() ? infrastructure : null;
                    if (untrustedInfrastructure != null && t4.getT8().getT3().filter(k -> !k.inCluster()).isPresent()) {
                        // La keytab d'une connexion kerbérisée ne part jamais vers un cluster du locataire (ADR 0025) ;
                        // seconde barrière (KerberosConnections refuse avant toute lecture). ADR 0114, lot K3 (amende
                        // l'ADR 0088 §4) : une clé qui RESTE dans le cluster du client (cluster-secret) passe.
                        return Mono.error(graal.systems.system.UntrustedClusters.refusal(untrustedInfrastructure,
                                List.of("the Kerberos keytab of a data connection")).orElseThrow());
                    }
                    if (untrustedCluster && bindings.hasSecretMaterial()) {
                        // ADR 0109 : les identifiants d'une connexion LIÉE (mot de passe, jeton, clés, DSN, certificat
                        // épinglé) ne partent jamais vers un cluster du locataire — refus nommé, avant tout objet.
                        return Mono.error(untrustedInfrastructure != null
                                ? graal.systems.system.UntrustedClusters.refusal(untrustedInfrastructure,
                                List.of("the credentials of the bound data connections (connection_bindings)")).orElseThrow()
                                : StandardErrorCodes.INFRASTRUCTURE_NOT_TRUSTED.wrapAsException(withTargetAndMetadata.getId(),
                                "the credentials of the bound data connections (connection_bindings)"));
                    }
                    // ADR 0101 : STS armé ET `allow-untrusted` — une infrastructure non fiable reçoit les bibliothèques
                    // et le staging hadoop par des identifiants TEMPORAIRES bornés, plus jamais les clés du locataire.
                    // Jamais un device (ADR 0027, inchangé).
                    boolean scopedUntrusted = untrustedInfrastructure != null && this.runStorageCredentials.allowsUntrusted();
                    if (untrustedInfrastructure != null) {
                        // Refus NOMMÉ, avant tout objet Kubernetes, de ce que le lancement a réellement résolu (le
                        // domaine a déjà refusé ce que le job déclare) — jamais une omission silencieuse.
                        Optional<graal.systems.core.InternalException> refused = graal.systems.system.UntrustedClusters.refusal(
                                untrustedInfrastructure, withheldOnUntrustedInfrastructure(tenant, job, jobRun, identity, t4.getT4(),
                                        t4.getT5().isPresent(), !t4.getT6().env().isEmpty(), t4.getT8().getT1().isPresent(),
                                        t4.getT8().getT2().isPresent(), scopedUntrusted));
                        if (refused.isPresent()) {
                            return Mono.error(refused.get());
                        }
                    }
                    Map<String, String> lowCodeS3Secret = untrustedCluster ? Map.of() : lowCodeS3SecretData(t4.getT5());
                    // Dette 34 : LowCodeSecrets refuse déjà un run sur device ; seconde barrière ici.
                    Map<String, String> lowCodeSecretData = new LinkedHashMap<>(untrustedCluster ? Map.of() : t4.getT6().env());
                    Set<String> lowCodeDestinations = new LinkedHashSet<>(untrustedCluster ? Set.of() : t4.getT6().hosts());
                    // ADR 0109 : l'hôte d'un entrepôt géré lié, relu au lancement (les connexions liées sont déjà citées).
                    if (!onDevice) {
                        lowCodeDestinations.addAll(bindings.hosts());
                    }
                    // Lot L1 : les connexions que le job cite, et l'identifiant de registre de son image privée.
                    RunConnections.Destinations connectionDestinations = onDevice ? RunConnections.Destinations.NONE : t4.getT7();
                    Optional<RegistryPullSecret.Auth> registryAuth = untrustedCluster ? Optional.empty() : t4.getT8().getT1();
                    // Sqoop clé en main : le mot de passe de la connexion au Secret du run (secretKeyRef), sa
                    // destination à l'egress du run, l'URL et l'utilisateur au gabarit (SqoopConnections).
                    Optional<SqoopConnections.Resolved> sqoopConnection = untrustedCluster ? Optional.empty() : t4.getT8().getT2();
                    sqoopConnection.ifPresent(c -> {
                        lowCodeSecretData.putAll(c.env());
                        lowCodeDestinations.addAll(c.hosts());
                    });
                    // HDFS kerbérisé : la keytab au Secret du run (init-container kinit seul), le principal et le
                    // krb5.conf au gabarit. Jamais dans lowCodeSecretData : ses noms deviennent des variables du
                    // conteneur PRINCIPAL.
                    // Lot K3 : vers une infrastructure non fiable, seul un Secret du cluster du client (rien ne part de graal).
                    Optional<KerberosConnections.Resolved> kerberos = t4.getT8().getT3()
                            .filter(k -> !untrustedCluster || (untrustedInfrastructure != null && k.inCluster()));
                    // Le métastore Hive cité : spark_catalog sur le métastore du client, pour CE run (le job en mémoire) ;
                    // le principal du namenode d'une connexion hdfs kerbérisée citée, si le job ne le pose pas (lot K1).
                    HiveMetastoreConnections.apply(job, t4.getT8().getT4());
                    List<ResolvedLibrary> secretLibraries = untrustedCluster && !scopedUntrusted ? List.of() : resolvedLibraries;
                    boolean shipsTenantStorage = !onDevice && (!untrustedCluster || scopedUntrusted);

                    String key = Utils.sig40(job.getId(), jobRun.getId());
                    // ADR 0101 : au plus UN AssumeRole, AVANT tout objet Kubernetes (un refus ne laisse rien derrière).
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
                                // Contre-revue (I) : un cluster du locataire (device, infrastructure non fiable) ne reçoit
                                // aucune adresse interne de la plateforme — ni Keycloak interne, ni IP de la plateforme.
                                root.put("authUrl", untrustedCluster ? StringUtils.defaultString(this.authEndpointPublic) : this.authEndpointInternal);
                                root.put("namespace", namespace);
                                root.put("platformIps", untrustedCluster ? List.of() : this.platformIps);
                                root.put("kubeConfig", kubernetesClient.getConfiguration());
                                root.put("firewallRules", firewallRules);
                                root.put("instanceTypes", instanceTypes);
                                root.put(KEY, key);
                                root.put("toolboxImage", this.runtimeImageResolver.toolbox());
                                // F4.3 (lot L05) : le placement GPU de la cible et le nombre de cartes du type
                                // d'instance du pod. JobManager a déjà refusé une cible sans GPU (400) ;
                                // ceci est la seconde barrière, au rendu.
                                if (job.getOptions().isGpu()) {
                                    root.put(GPU_MODEL, gpuModel(withTargetAndMetadata, job, instanceTypes));
                                }
                                // C4 : le discriminant des gabarits, paresseux (preLowCode remplace le job).
                                TemplateTypes.withJobType(root);
                                if (untrustedCluster) {
                                    // L'API telle qu'on la joint de l'extérieur : jamais l'URL interne (ni celle des métadonnées).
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
                                    // ADR 0027 : services locaux de l'appareil, noms en propriétés, absence journalisée.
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

                                // ADR 0106, lot H2d : plus de jeton Hive « GRAALSYSTEMS » déposé dans une ConfigMap du
                                // run (métadonnée de locataire `metastore-endpoint`, métastore propriétaire du legacy) ;
                                // un job Spark lit le métastore du CLIENT par sa connexion (HiveMetastoreConnections).

                                // Le NOM seulement : le Secret est créé après le Job, dont il dépend (ownerReference).
                                String credentialsSecret = runCredentialsSecret(tenant, identity, secretLibraries, key);
                                if (kerberos.isPresent()) {
                                    // ADR 0114, K1 : le sidecar natif krb5-renew exige Kubernetes ≥ 1.29 (sinon 501 nommé).
                                    // Lot K3b : des jetons de délégation n'ont ni kinit ni sidecar.
                                    if (!kerberos.get().delegationTokens()) {
                                        KerberosConnections.requireNativeSidecar(kubernetesClient);
                                    }
                                    root.put(KerberosConnections.MODEL, kerberos.get().model());
                                    // Le NOM porte le rendu Kerberos des gabarits (`kerberos?? && runCredentialsSecret??`). Lot
                                    // K3 : aucune clé n'y entre (Secret du cluster du client) ; sans autre entrée, le Secret du
                                    // run n'est pas créé (createRunCredentialsSecret) et aucun conteneur ne le cite.
                                    if (credentialsSecret == null) {
                                        credentialsSecret = runCredentialsSecretName(key);
                                    }
                                }
                                // Pont YARN, mode réparti : ce pod est le NodeManager émulé de l'ApplicationMaster ;
                                // le jeton d'enregistrement et la clé des NMTokens de L'APPLICATION vont au Secret du run.
                                Optional<String> yarnApplication = untrustedCluster ? Optional.empty() : distributedYarnApplication(job, jobRun);
                                if (yarnApplication.isPresent()) {
                                    byte[] yarnKey = yarnKey();
                                    if (yarnKey == null) {
                                        throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                                                "application YARN en mode réparti sans clé de pont (GRAAL_YARN_TOKEN_KEY)");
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
                                // SEC-4 : les identifiants de métriques passent eux aussi par le Secret du run, qui
                                // existe alors même sans identité ni bibliothèque.
                                // Une infrastructure non fiable ne reçoit pas les identifiants de métriques que la plateforme
                                // a pu poser dans ses métadonnées : le run tourne, ses métriques ne partent pas.
                                Map<String, String> metricsSecret = untrustedInfrastructure != null ? Map.of() : metricsCredentials(withTargetAndMetadata);
                                if (credentialsSecret == null && !metricsSecret.isEmpty()) {
                                    credentialsSecret = runCredentialsSecretName(key);
                                }
                                // Contre-revue (C) : un job hadoop sur le datalake S3 du locataire lisait ses clés EN CLAIR
                                // dans la spec de `fetch-job-xml`. Elles passent par le Secret du run (secretKeyRef), et
                                // jamais vers un cluster du locataire (refusé plus haut, ou omis pour un device).
                                // ADR 0101 : avec STS, les identifiants TEMPORAIRES du staging (lecture) — rangés à part
                                // (RUN_SECRET_STORAGE) : la seconde barrière d'une infrastructure non fiable ne les compte
                                // pas parmi « les secrets du run », ils lui sont destinés quand `allow-untrusted` est vrai.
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
                                        // 3b : l'utilisateur de staging est celui que graal calcule pour ce job.
                                        root.put("hadoopStagingUser", RunStorageScopes.stagingUser(tenant, job));
                                        root.put("datalakeS3SessionToken", true);
                                    }
                                }
                                if (sts != null && secretLibraries.stream().anyMatch(l -> l.getLibrary() instanceof FileLibrary)) {
                                    root.put(RUN_STORAGE_SESSION, true);
                                }
                                // ADR 0071, addendum du 2026-11-04 : le run d'un test de connexion. Le run.sh est celui de la
                                // sonde (prePython), le secret de la connexion va au Secret du run (secretKeyRef) — jamais vers
                                // un cluster du locataire.
                                if (connectionTest.isPresent() && graal.systems.system.ConnectionTestRuns.kerberos(connectionTest.get().connection())) {
                                    // ADR 0114, lot K4 : une connexion KERBÉRISÉE. Le ticket est celui d'un run qui la cite
                                    // (KerberosConnections, modèle `kerberos` ci-dessus : kinit + krb5-renew, keytab au seul
                                    // Secret du run) ; la sonde ne reçoit AUCUN secret (pas de GRAAL_PROBE_SECRET), seulement le
                                    // geste du type, sur l'image de runtime qui porte son client.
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
                                // ADR 0109 : les connexions LIÉES. Les valeurs secrètes et les fichiers au Secret du run
                                // (clés `binding.<NOM>`), lus par secretKeyRef ou montés en lecture seule dans le conteneur
                                // principal ; le reste en clair. Cluster non fiable : refusé plus haut.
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
                                // Le conteneur principal lit AWS_* par secretKeyRef (job.yaml.ftl), l'endpoint en clair.
                                t4.getT5().filter(s3 -> !untrustedCluster).ifPresent(s3 -> {
                                    root.put("lowcodeS3", true);
                                    root.put("lowcodeS3Endpoint", s3.endpoint());
                                    // Hadoop / Sqoop : la configuration S3A du run (sans identifiant : fournisseur
                                    // de l'environnement), écrite par run.sh (HadoopS3Access).
                                    if (HadoopS3Access.applies(job.getOptions())) {
                                        root.put(HadoopS3Access.MODEL, HadoopS3Access.properties(s3));
                                    }
                                });
                                sqoopConnection.filter(c -> c.url() != null)
                                        .ifPresent(c -> root.put(SqoopConnections.MODEL, c.model()));
                                // Évaluation Hadoop : des URL et un utilisateur, aucun secret (HadoopAssessSources).
                                root.putAll(t4.getT8().getT5());
                                // Les NOMS seulement (LOWCODE_SECRET_<ID>) : les valeurs vont au Secret du run.
                                if (!lowCodeSecretData.isEmpty()) {
                                    root.put("lowcodeSecrets", List.copyOf(lowCodeSecretData.keySet()));
                                }
                                // L'egress du run vers les SEULES destinations de ces secrets et des connexions
                                // déclarées du projet (lot L07 : HDFS, API publique) — /32 résolus maintenant :
                                // sans lui, la base déclarée était aussi fermée que les autres.
                                // Lot L1 (ADR 0083 §2) : tous les types de job, via les connexions citées. Un hôte
                                // `<svc>.<ns>.svc` devient une règle namespace + port (jamais un ipBlock), une
                                // connexion `http` un FQDN exact (CiliumNetworkPolicy), le reste des /32.
                                Set<String> allDestinations = new java.util.LinkedHashSet<>(lowCodeDestinations);
                                allDestinations.addAll(connectionDestinations.hostPorts());
                                // kafka-mirror (ADR 0105, H10) : les brokers des deux flux, et eux seuls.
                                allDestinations.addAll(KafkaMirrorSources.destinations(root));
                                RunConnections.Destinations classified = RunConnections.classify(allDestinations);
                                Set<String> clusterPorts = new java.util.LinkedHashSet<>(classified.clusterPorts());
                                clusterPorts.addAll(connectionDestinations.clusterPorts());
                                List<Map<String, Object>> extraEgress = new java.util.ArrayList<>();
                                if (!classified.hostPorts().isEmpty()) {
                                    extraEgress.addAll(LowCodeEgress.resolve(classified.hostPorts()));
                                }
                                // ADR 0114, K2 (PR 3) : les KDC d'un realm DÉCLARÉ, sous la politique de destination
                                // (allowed-cidrs) — jamais boucle locale, lien local ni adresse privée non ouverte.
                                if (!connectionDestinations.realmKdcs().isEmpty()) {
                                    extraEgress.addAll(KerberosRealmEgress.resolve(connectionDestinations.realmKdcs(),
                                            graal.systems.core.net.DestinationPolicy.of(this.connectionsAllowedCidrs),
                                            graal.systems.system.KerberosKdcs.clusterAddresses(this.kerberosClusterCidrs),
                                            message -> StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(message)));
                                }
                                // Connexion `http` épinglée (2026-10-27, DataConnection#address) : le nom résolu PAR LE POD
                                // (hostAliases) vers l'adresse déclarée, et un egress /32 sur son port — ni DNS ni FQDN.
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
                                // Lot KG1 : la sortie vers les pods du KDC GÉRÉ du locataire (port du conteneur, labels
                                // du KDC), posée par la plateforme — même quand il vit dans le namespace d'exécution.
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
                                // Lot L1 (ADR 0083 §1) : le SEUL Secret de pull d'un run, `<clé>-pull`, créé plus bas.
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

                                // Le cluster de CE run doit être suivi AVANT que le Job ne s'y termine :
                                // sinon l'événement `complete` passe inaperçu, aucun usage n'est écrit et
                                // les coûts restent vides. Idempotent.
                                if (this.runEventWatcher != null) {
                                    if (withTargetAndMetadata instanceof Infrastructure infra) {
                                        // Le suivi lit lui-même le propriétaire de l'infrastructure (partagée : tous les locataires).
                                        this.runEventWatcher.ensureWatched(infra.getId(), infra.getName(), target);
                                    } else {
                                        // Le cluster d'un device appartient à SON locataire : le suivi n'y accepte que ses runs.
                                        this.runEventWatcher.ensureWatched(withTargetAndMetadata.getId(), withTargetAndMetadata.getId(),
                                                target, tenant.getId());
                                    }
                                }

                                // L'image du conteneur principal : résolue APRÈS preRun, parce que preLowCode
                                // remplace `job` dans le modèle par le job traduit (spark, python…).
                                // ADR 0114, K4 : le run du test d'une connexion kerbérisée tourne sur l'image du client du geste.
                                root.put("image", root.get(CONNECTION_PROBE_IMAGE) instanceof String probeImage ? probeImage
                                        : this.runtimeImageResolver.resolve((Job) root.get("job")));

                                // Seconde barrière (2026-10-24) : ce que preRun a voulu mettre au Secret du run (mot de passe
                                // d'entrepôt ou git, clés du pont YARN…) ne part pas vers une infrastructure non fiable.
                                if (untrustedInfrastructure != null && (root.get(RUN_SECRET_EXTRA) instanceof Map<?, ?> extra && !extra.isEmpty()
                                        || root.get(RUN_SECRET_ALWAYS) instanceof Map<?, ?> always && !always.isEmpty())) {
                                    throw StandardErrorCodes.INFRASTRUCTURE_NOT_TRUSTED.wrapAsException(untrustedInfrastructure.getId(),
                                            "the secrets of the run (passwords, bridge keys)");
                                }

                                // job — derrière SA NetworkPolicy (ADR 0019) : créée AVANT le Job, puis
                                // recréée possédée par lui (RunNetworkPolicies#deploy). Entrée : les pods du
                                // run seuls, job continu compris — il n'a plus d'Ingress depuis le 2026-11-26
                                // (décision B de Vincent, ADR 0018), donc plus d'ouverture au namespace de l'ingress.
                                HasMetadata owner = this.runNetworkPolicies.deploy(kubernetesClient, this.freemarkerRenderer,
                                        root, namespace, key, null,
                                        () -> job.isContinuous()
                                                ? deployContinuousJob(job, kubernetesClient, namespace, root)
                                                : deployJob(job, kubernetesClient, namespace, root));
                                // Flink standalone, Beam sur FlinkRunner : le cluster du run, possédé par son Job.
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
                                // ADR 0114, K2 (PR 3) : GRAAL_KRB5_PASSWORD pour une identité `password`, sinon GRAAL_KRB5_KEYTAB.
                                // Lot K3 : un Secret du cluster du client n'entre JAMAIS au Secret du run (graal ne l'a pas lu).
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
                                    // Le cluster standalone du run : spark, hive et apachesqoop distribués (ADR 0047, 0105 H7).
                                    if (root.get(SPARK_DISTRIBUTED) != null && owner != null) {
                                        createSparkDistributedResources(kubernetesClient, this.freemarkerRenderer, root, namespace, owner);
                                    }
                                    // Ses Secrets existent : le Job suspendu reprend, ses pods partent maintenant.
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
     * Les identifiants TEMPORAIRES du run (ADR 0101), ou vide : STS coupé, rien du stockage du locataire à remettre,
     * ou cluster qui ne doit rien recevoir. Un refus du STS devient l'erreur nommée du lancement
     * ({@code RUN_STORAGE_CREDENTIALS_UNAVAILABLE} 503 + {@code Retry-After}, ou {@code RUN_STORAGE_CREDENTIALS_REFUSED} 400).
     */
    Mono<Optional<graal.systems.core.storage.sts.TemporaryCredentials>> runStorageCredentials(Tenant tenant, Job job,
                                                                                              List<ResolvedLibrary> libraries, boolean ships) {
        return runStorageCredentials(tenant, job, libraries, ships, graal.systems.core.storage.sts.RunStorageCredentials.PLATFORM_AUDIENCE);
    }

    /** Idem, en nommant où les identifiants seront remis (clé du cache : jamais partagés entre fiable et non fiable). */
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

    /** Clés du Secret du run où un job hadoop lit les identifiants du datalake S3 du locataire (secretKeyRef). */
    static final String RUN_CREDENTIALS_DATALAKE_ACCESS_KEY_ID = "GRAAL_DATALAKE_ACCESS_KEY_ID";
    static final String RUN_CREDENTIALS_DATALAKE_SECRET_ACCESS_KEY = "GRAAL_DATALAKE_SECRET_ACCESS_KEY";

    static final String RUN_CREDENTIALS_DATALAKE_SESSION_TOKEN = "GRAAL_DATALAKE_SESSION_TOKEN";

    /** Les identifiants du datalake S3 du locataire pour un job hadoop, vide sinon (contre-revue du 2026-10-24, C). */
    static Map<String, String> hadoopDatalakeSecret(Job job, Tenant tenant) {
        return hadoopDatalakeSecret(job, tenant, null);
    }

    /** Avec {@code sts} (ADR 0101) : les identifiants TEMPORAIRES du run (staging du job en lecture), jamais les clés du lac. */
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
     * Ce que le lancement a résolu et qu'une infrastructure NON fiable ne recevra pas (revue du 2026-10-24) :
     * la liste nourrit le refus nommé {@code INFRASTRUCTURE_NOT_TRUSTED}.
     */
    static List<String> withheldOnUntrustedInfrastructure(Tenant tenant, Job job, JobRun jobRun, Identity identity, List<ResolvedLibrary> libraries,
                                                         boolean objectStorageKeys, boolean platformSecrets,
                                                         boolean registryCredentials, boolean connectionPassword) {
        return withheldOnUntrustedInfrastructure(tenant, job, jobRun, identity, libraries, objectStorageKeys, platformSecrets,
                registryCredentials, connectionPassword, false);
    }

    /**
     * @param scopedTenantStorage vrai quand les bibliothèques et le staging hadoop partent en identifiants TEMPORAIRES
     *                            bornés (ADR 0101, {@code graal.storage.sts.allow-untrusted}) : ils ne sont plus retenus.
     *                            Les clés d'un BUCKET (low-code, s3a, SAS : {@code objectStorageKeys}) le restent.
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
     * L'application YARN en mode réparti que porte ce run : job du pont (labels {@code graal.systems/yarn-bridge}),
     * paramètre = description de l'application (base64, posée par graal-api) en mode {@code distributed}.
     */
    static Optional<String> distributedYarnApplication(Job job, JobRun run) {
        if (job.getLabels() == null || StringUtils.isBlank(job.getLabels().get(graal.systems.system.yarn.YarnApplications.LABEL_BRIDGE))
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
            log.warn("Paramètre du run {} illisible comme application YARN : {}", run.getId(), e.getMessage());
        }
        return Optional.empty();
    }

    /**
     * Pont YARN, mode réparti (ADR 0054, phase 2) : un pod par conteneur demandé par l'ApplicationMaster, chacun
     * un Job d'un pod ({@code yarn.container.job.yaml.ftl}) possédé par le Job principal du run, sous sa
     * NetworkPolicy, avec les identifiants S3 et le jeton de NodeManager du Secret du run. Le Job principal doit
     * exister (le run est lancé) ; un slot déjà créé n'est pas recréé.
     */
    @Override
    public Mono<Integer> createYarnContainers(Tenant tenant, Job job, JobRun run, String applicationId,
                                              List<graal.systems.system.adapter.YarnContainerSchedulerAdapter.ContainerSpec> specs) {
        if (yarnKey() == null) {
            return Mono.error(new FeatureDisabledException("yarn-bridge"));
        }
        if (!applicationId.equals(distributedYarnApplication(job, run).orElse(null))) {
            return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException("run sans application YARN répartie " + applicationId));
        }
        return Mono.zip(getTarget(tenant, run.getInfrastructureId(), run.getDeviceId()), lowCodeS3(tenant, job, run))
                .publishOn(Schedulers.boundedElastic())
                .flatMap(t -> {
                    WithTargetAndMetadata target = t.getT1();
                    if (graal.systems.system.UntrustedClusters.isUntrusted(target) || t.getT2().isEmpty()) {
                        return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                                "conteneurs YARN : infrastructure et bucket du pont exigés"));
                    }
                    String endpoint = t.getT2().get().endpoint();
                    String key = Utils.sig40(job.getId(), run.getId());
                    return this.kubernetesClientFactory.usingKubeClientWhen((KubernetesTarget) target.getTarget(), client -> Mono.fromCallable(() -> {
                        String namespace = this.namespaceUtils.getRunNamespace(tenant, (KubernetesTarget) target.getTarget());
                        io.fabric8.kubernetes.api.model.batch.v1.Job main = client.batch().v1().jobs().inNamespace(namespace)
                                .withName(key + "-job").get();
                        if (main == null) {
                            throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("le run " + run.getId() + " n'a pas de Job principal");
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
                            // le JVM du NodeManager émulé (192 Mo) et sa marge, en plus du conteneur
                            root.put("podMemoryMb", spec.memoryMb() + 384);
                            root.put("image", this.runtimeImageResolver.resolve(job));
                            root.put("applicationId", applicationId);
                            root.put("bridgeUrl", this.yarnNodesUrl);
                            root.put("schedulerAddress", this.yarnSchedulerAddress);
                            root.put("s3Endpoint", endpoint == null ? "" : endpoint);
                            root.put("runCredentialsSecret", runCredentialsSecretName(key));
                            root.put("runnerServiceAccount", this.runnerServiceAccount);
                            if (this.runTelemetry != null) {
                                // Les conteneurs YARN d'un run portent les mêmes OTEL_* que son pod principal.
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
                        log.info("Run {} (application YARN {}) : {} pod(s) de conteneur créé(s)", run.getId(), applicationId, created);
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
     * Le Service d'un job docker continu, POSSÉDÉ par son Deployment : le ramasse-miettes le supprime avec lui.
     * Un Service refusé retire le Deployment (pas de service à moitié déployé) et l'erreur remonte.
     *
     * <p>Aucun Ingress depuis le 2026-11-26 (décision B de Vincent, ADR 0018, précision du 2026-11-26) : le Role
     * {@code graal-scheduler} n'accorde pas les Ingresses ({@code deploy/install/graal-run-rbac.yaml}, k3d, paved road
     * — la création rendait 403 depuis #934), et les accorder aurait fait poser par cert-manager un Secret TLS dans
     * {@code graal-run} (règle 9 de {@code backend/CLAUDE.md}). Le service est joignable DANS le cluster seulement :
     * Service ClusterIP {@code continuous-job-<id du job>.<namespace>.svc}, port 8080 → {@code options.port} du
     * conteneur. La NetworkPolicy du run n'y admet que les pods du MÊME run ; un opérateur du cluster peut
     * passer par {@code kubectl port-forward} (non rejoué). Aucune URL publique. Statique pour {@code ContinuousJobDeploymentTest}.</p>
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
            log.error("Job continu {} : Service refusé, le Deployment {} est supprimé", root.get(KEY), owner.getMetadata().getName(), e);
            try {
                kubernetesClient.apps().deployments().inNamespace(namespace).withName(owner.getMetadata().getName()).delete();
            } catch (RuntimeException deletion) {
                log.warn("Deployment {} non supprimé après le refus de son Service", owner.getMetadata().getName(), deletion);
            }
            throw e;
        }
    }

    private HasMetadata deployJob(Job job, KubernetesClient kubernetesClient, String namespace, Map<String, Object> root) {
        // ADR 0097 : une construction d'image de runtime a son PROPRE gabarit (deux conteneurs, rien du graphe de run
        // d'un job ordinaire) ; job.yaml.ftl ne sait toujours pas rendre le type `runtime` (dette 53).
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
     * Le Service headless d'un entraînement distribué (ADR 0048), créé APRÈS le Job indexé avec une
     * {@code ownerReference} vers lui : le ramasse-miettes le détruit avec le Job (TTL, arrêt, ménage),
     * sans verbe de plus que {@code services create} (Role {@code graal-scheduler}). Les pods qui
     * démarrent avant lui attendent leur nom ({@code distributed.prelude.sh.ftl}). S'il est refusé,
     * le Job est supprimé (par son nom) et l'erreur remonte : le run échoue au lancement, aucun pod
     * n'attend pour rien un rendez-vous impossible. Statique pour {@code DistributedRunObjectsTest}.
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
            log.error("Service headless du run {} refusé : suppression du Job {}", root.get(KEY), owner.getMetadata().getName(), e);
            try {
                kubernetesClient.batch().v1().jobs().inNamespace(namespace).withName(owner.getMetadata().getName()).delete();
            } catch (RuntimeException ignored) {
                log.warn("Job {} non supprimé après le refus de son Service", owner.getMetadata().getName(), ignored);
            }
            throw e;
        }
    }

    /** La clé du modèle GPU des gabarits (F4.3, lot L05). */
    static final String GPU_MODEL = "gpu";

    /**
     * Le modèle {@code gpu} : ressource étendue, nombre de cartes (celles du type d'instance du pod),
     * sélecteur de nœud et tolérances DÉCLARÉS par l'infrastructure ({@link GpuScheduling}). Une cible
     * sans GPU, ou un type d'instance sans carte, est refusé ici aussi (seconde barrière). Statique
     * pour les tests de rendu.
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
     * Un entraînement distribué TensorFlow, PyTorch, XGBoost ou MXNet (ADR 0048) : pose le modèle
     * {@code distributed} ({@link DistributedTrainingMode}) puis crée la ConfigMap {@code run.sh} —
     * RIEN d'autre avant le Job : ni ServiceAccount, ni RoleBinding, ni CRD Kubeflow (ADR 0018).
     */
    static void createDistributedResources(KubernetesClient kubernetesClient, FreemarkerRenderer freemarkerRenderer,
                                           Map<String, Object> root, String namespace,
                                           Map<String, InstanceType> instanceTypes, String template) {
        Job job = (Job) root.get("job");
        Map<String, Object> distributed = DistributedTrainingMode.model(job.getOptions(), (String) root.get(KEY), namespace, instanceTypes);
        if (distributed != null && root.get(GPU_MODEL) instanceof Map<?, ?> gpu && gpu.get("count") instanceof Integer cards) {
            // torchrun : un processus par carte du pod (F4.3).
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
                            // Une bibliothèque absente du stockage arrête le lancement, nommée : depuis que
                            // S3BlobStorageClient rend une clé absente VIDE (et non une exception), un
                            // switchIfEmpty manquant ici ferait partir le job SANS sa bibliothèque.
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
     * ADR 0097 : un run de construction d'image de runtime du locataire. Le modèle est recalculé
     * ({@link RuntimeBuildRun#model}), l'egress du run limité au registre et à l'index de la plateforme,
     * l'identifiant de poussée (secret scellé du LOCATAIRE) posé dans le Secret du run sous
     * {@value RuntimeBuildRun#AUTH_KEY} — monté dans le seul conteneur de poussée — et les scripts dans la
     * ConfigMap du run. Jamais vers un cluster que le locataire contrôle.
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
        // L'egress du run : le registre (poussée, et base) et l'index pip, rien d'autre (ADR 0019 / 0083 §2).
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
                    log.info("Construction {} : {} paquet(s) sur {} → {}", jobRun.getId(), model.get("requirementCount"), model.get("baseImage"), model.get("target"));
                })
                .then();
    }

    /**
     * Le ServiceAccount des charges de travail — <strong>fourni par la plateforme</strong>, plus
     * jamais fabrique ici.
     *
     * <h2>Ce que cette methode faisait, et pourquoi c'etait un 403 garanti</h2>
     * <p>Elle creait, <strong>pour chaque job</strong> :</p>
     * <ol>
     *   <li>un {@code Secret} de type {@code kubernetes.io/dockerconfigjson} dans le namespace
     *       d'execution. Or {@code graal-run} <strong>ne doit recevoir aucun Secret</strong> :
     *       c'est la decision qui protege du code utilisateur qui irait lire les cles du voisin.
     *       Les images de runtime vivent dans le projet Harbor <strong>public</strong>
     *       {@code graal-runtime} et se tirent anonymement — le pull secret n'a plus d'objet ;</li>
     *   <li>un {@code ServiceAccount} {@code <jobId>-sa}, que le Role {@code graal-scheduler}
     *       interdit de creer ;</li>
     *   <li>un {@code RoleBinding} de ce compte vers le ClusterRole <strong>{@code edit}</strong>.
     *       C'est-a-dire : chaque pod de job utilisateur pouvait modifier tout le namespace. Meme
     *       si la creation avait ete permise, c'etait le defaut a ne pas porter en production.</li>
     * </ol>
     *
     * <p>Desormais le compte vient de {@code graal.run.service-account} ({@code GRAAL_RUNNER_SERVICE_ACCOUNT},
     * defaut {@code graal-runner}), et le gabarit ne monte meme pas son jeton
     * ({@code automountServiceAccountToken: false}) : un job utilisateur n'a rien a demander a
     * l'apiserver.</p>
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
     * Job NOTEBOOK (ADR 0042 §4) : la ConfigMap {@code run.sh} seule, comme un job python. Les valeurs de
     * l'utilisateur passent au gabarit déjà ENCODÉES ({@link #notebookModel}) : le notebook inline et les
     * paramètres en base64, le reste entre apostrophes (`shq`).
     */
    private void preNotebook(KubernetesClient kubernetesClient, String namespace, Map<String, Object> root,
                             graal.systems.system.NotebookOptions notebook) {
        root.putAll(notebookModel(notebook));
        ConfigMap runSh = kubernetesClient.configMaps().inNamespace(namespace)
                .load(this.freemarkerRenderer.renderFromTemplate("notebook.run.sh.yaml.ftl", root))
                .item();
        kubernetesClient.configMaps().resource(runSh).create();
    }

    /** Le modèle du gabarit {@code notebook.run.sh.ftl} ; public pour {@code TemplateModels}. */
    public static Map<String, Object> notebookModel(graal.systems.system.NotebookOptions notebook) {
        // Le calcul vit dans le modèle (NotebookRunModel) : le chemin edge (ADR 0085) rend le même run.sh.
        return graal.systems.system.NotebookRunModel.of(notebook);
    }

    private void prePython(KubernetesClient kubernetesClient, Tenant tenant, String
            namespace, Map<String, Object> root, KubernetesTarget target) {
        // run.sh — celui de la sonde pour un test de connexion (ADR 0071, addendum du 2026-11-04).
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
     * Flink LOCAL (ADR 0044) : {@code flink run -t local}, un mini-cluster dans le pod du Job, une seule
     * ConfigMap ({@code run.sh}). Plus de {@code run-application --target kubernetes-application} ni de
     * ConfigMap des gabarits de pod JobManager/TaskManager : ce mode créait ses pods par l'apiserver,
     * avec un ServiceAccount et un kubeconfig par job (règle 8, ADR 0018).
     */
    private void preFlink(KubernetesClient kubernetesClient, Job job, String namespace, List<ResolvedLibrary> libraries,
                          Map<String, Object> root, Map<String, InstanceType> instanceTypes) {
        // Cluster STANDALONE (number_task_managers ≥ 1) : JobManager et TaskManagers sur l'image du job.
        FlinkClusterSpec.of(job.getOptions()).ifPresent(spec -> root.put(RunFlinkCluster.MODEL, RunFlinkCluster.model(
                (String) root.get(KEY), spec, instanceTypes, ((FlinkOptions) job.getOptions()).getConf(),
                this.runtimeImageResolver.resolve(job))));
        createFlinkLocalResources(kubernetesClient, this.freemarkerRenderer, root, namespace, instanceTypes, job, libraries);
    }

    /**
     * Lot L04 (2026-10-10) : les types JVM, flux et Hadoop du registre §0. Un pod, une ConfigMap
     * {@code run.sh} ({@link JvmRuntimeMode}) — et, pour Beam sur FlinkRunner, la ConfigMap du cluster
     * Flink du run ({@link RunFlinkCluster}), dont les Deployments suivent le Job.
     */
    private void preJvmFamily(KubernetesClient kubernetesClient, Job job, String namespace, List<ResolvedLibrary> libraries,
                              Map<String, Object> root, Map<String, InstanceType> instanceTypes, String key) {
        if (job.getOptions() instanceof BeamOptions beam) {
            // §3.22 : JobManager sur `flink` ; TaskManagers sur `flink-beam` (harnais SDK Python) pour un pipeline
            // Python, sur `flink` pour un pipeline Java. Une image absente : 501 runtime-image/<nom>.
            FlinkClusterSpec.of(beam).ifPresent(spec -> root.put(RunFlinkCluster.MODEL, beam.usesPython()
                    ? RunFlinkCluster.pythonModel(key, spec, instanceTypes,
                            this.runtimeImageResolver.require(RuntimeImageResolver.FLINK),
                            this.runtimeImageResolver.require(RuntimeImageResolver.FLINK_BEAM))
                    : RunFlinkCluster.model(key, spec, instanceTypes, Map.of(),
                            this.runtimeImageResolver.require(RuntimeImageResolver.FLINK))));
        }
        if (job.getOptions() instanceof HiveOptions || job.getOptions() instanceof SqoopOptions) {
            // ADR 0105, lot H7 : hive (spark-sql) et la façade Sqoop sur le cluster Spark standalone du run.
            prepareSparkDistributed(job, instanceTypes, key, namespace, root);
        }
        createJvmFamilyResources(kubernetesClient, this.freemarkerRenderer, root, namespace, instanceTypes, job, libraries);
    }

    /** Le gabarit {@code run.sh} de chaque type de la famille JVM ({@link JvmRuntimeMode}). */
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
            // §3.22 : le pilote Beam Python (DirectRunner, ou FlinkRunner par le serveur de jobs préchargé).
            return "beam-python.run.sh.yaml.ftl";
        }
        return "jvm.run.sh.yaml.ftl";
    }

    /** Statique pour que {@code JvmFamilyRunObjectsTest} le rejoue contre un apiserver simulé. */
    static void createJvmFamilyResources(KubernetesClient kubernetesClient, FreemarkerRenderer freemarkerRenderer,
                                         Map<String, Object> root, String namespace, Map<String, InstanceType> instanceTypes,
                                         Job job, List<ResolvedLibrary> libraries) {
        if (job.getOptions() instanceof BeamOptions beam && beam.usesPython()) {
            // Beam Python : pas de jar principal ; le fichier du pipeline est une bibliothèque du job (/workspace).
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

    /** Statique pour que {@code LocalRuntimeRunObjectsTest} le rejoue contre un apiserver simulé. */
    static void createFlinkLocalResources(KubernetesClient kubernetesClient, FreemarkerRenderer freemarkerRenderer,
                                          Map<String, Object> root, String namespace, Map<String, InstanceType> instanceTypes,
                                          Job job, List<ResolvedLibrary> libraries) {
        Object mainLibrary = ((FlinkOptions) job.getOptions()).getMainLibrary();
        root.put("main_file", libraries.stream().filter(l -> java.util.Objects.equals(l.getLibrary(), mainLibrary)).findFirst()
                .orElseThrow(() -> StandardErrorCodes.MISSING_PARAMETER.wrapAsException("main_library")));
        root.put("libraries", libraries.stream().filter(l -> !java.util.Objects.equals(l.getLibrary(), mainLibrary)).collect(Collectors.toList()));
        if (root.get(RunFlinkCluster.MODEL) != null) {
            // En cluster standalone, un jar posé dans CE pod n'est pas sur les TaskManagers (-C exige le
            // même chemin partout) : un seul jar, le principal, que le client envoie au JobManager.
            boolean extraJars = libraries.stream().anyMatch(l -> !java.util.Objects.equals(l.getLibrary(), mainLibrary)
                    && l.getName() != null && l.getName().endsWith(".jar"));
            if (extraJars) {
                throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("Flink en cluster standalone : un seul jar"
                        + " (main_library, avec ses dépendances) ; les bibliothèques .jar du job ne seraient pas sur les TaskManagers");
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
                            // Le mot de passe de la base cible, et celui du dépôt git, partent par le Secret du
                            // run (ADR 0025), lus par secretKeyRef dans le conteneur principal — JAMAIS dans une
                            // ConfigMap : liquibase.properties et run.sh en portaient la valeur en clair, et ces
                            // ConfigMaps restent dans graal-run après le run (2026-10-02).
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

    /** Le compte que Liquibase ouvre : l'entrepôt tel que le gabarit le lit (son {@code username}) et le mot de passe en clair. */
    record TargetDatabaseAccount(DataWarehouse dataWarehouse, String password) {
        @Override
        public String toString() {
            return "TargetDatabaseAccount[" + dataWarehouse.getId() + ", " + dataWarehouse.getUsername() + "]";
        }
    }

    /**
     * Le compte de la base cible d'une migration. Base GÉRÉE (ADR 0100, addendum du 2026-11-12) : le compte de MIGRATION
     * {@code graal_migrate} (écriture, non superutilisateur) — jamais {@code graal_ro} de l'entrepôt, qui ne peut rien
     * créer — remis seulement si l'IDENTITÉ du job a {@code /datawarehouse/edit} sur l'entrepôt
     * ({@code internalMigrationPassword}). Base EXTERNE : son compte et son secret, sous le droit du lanceur, comme avant.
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
     * Dask LOCAL (D1, v1.1 ; {@link LocalRuntimeMode}) : un {@code LocalCluster} dans le pod du Job,
     * une seule ConfigMap ({@code run.sh}). Plus de {@code KubeCluster} ni de ConfigMap
     * {@code kubernetes.yaml} : ses pods de workers exigeaient un ServiceAccount et un jeton (règle 8).
     */
    private void preDask(KubernetesClient kubernetesClient, Tenant tenant, String
            namespace, Map<String, Object> root, KubernetesTarget target, Map<String, InstanceType> instanceTypes) {
        createLocalRuntimeResources(kubernetesClient, this.freemarkerRenderer, root, namespace, instanceTypes, "dask.run.sh.yaml.ftl");
    }

    /**
     * dbt, Dask, Ray et Flink en mode local : pose le modèle {@code localRuntime} ({@link LocalRuntimeMode}),
     * puis crée la ConfigMap {@code run.sh} — RIEN d'autre : ni ServiceAccount, ni RoleBinding, ni CRD,
     * ni Secret hors celui du run (règles 8 et 9). Statique pour que {@code LocalRuntimeRunObjectsTest}
     * le rejoue contre un apiserver simulé qui refuse tout autre objet.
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

    /** dbt LOCAL (D1, v1.1) : la suite de commandes de {@link graal.systems.system.DbtCommands}, une ConfigMap. */
    private void preDbt(KubernetesClient kubernetesClient, Tenant tenant, Job job, String key, String
            namespace, Map<String, Object> root, KubernetesTarget target, Map<String, InstanceType> instanceTypes) {
        // ADR 0118 : projet tiré d'un dépôt git, cloné par l'init-container de la plateforme (image dlt, porteuse de git).
        if (job.getOptions() instanceof DbtOptions dbt && dbt.getRepository() != null) {
            String gitImage = this.runtimeImageResolver.require(RuntimeImageResolver.DLT);
            boolean password = putGitPassword(tenant, job, key, root);
            root.put(GitCloneModel.MODEL, GitCloneModel.model(dbt.getRepository(), password, gitImage));
        }
        createLocalRuntimeResources(kubernetesClient, this.freemarkerRenderer, root, namespace, instanceTypes, "dbt.run.sh.yaml.ftl");
    }

    /**
     * Le job que {@link #preLowCode} rend aux gabarits à la place du job low-code : mêmes champs,
     * options posées ensuite selon le mode, et des métadonnées qui disent {@code lowcode} et
     * {@code mode} — PAS la définition (fix/lowcode-definition, 2026-09-29 : elle finissait dans la
     * commande de l'init-container, lisible par {@code kubectl get pod -o yaml}).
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

        // fix/lowcode-definition (2026-09-29) : la DÉFINITION n'entre plus dans le modèle du gabarit.
        // Elle était collée dans la commande de l'init-container `low-code` (lisible par `kubectl get
        // pod -o yaml` depuis graal-run, clés S3 comprises). Le pod n'envoie plus que la référence de
        // son run à POST /code?download ; le serveur relit la définition stockée dans le job.
        Metadata metadata = new Metadata();
        metadata.any().put("lowcode", true);
        metadata.any().put("mode", options.getMode());
        newJob.setMetadata(metadata);
        return newJob;
    }

    private void preLowCode(KubernetesClient kubernetesClient, Tenant tenant, KubernetesTarget target, Job job, JobRun jobRun, WithTargetAndMetadata withTargetAndMetadata, Identity identity, String namespace, Map<String, Object> root, String key, Map<String, InstanceType> instanceTypes) {

        LowCodeOptions options = (LowCodeOptions) job.getOptions();
        // L'init-container télécharge le code sous l'identité du job (POST /code?download) : sans
        // elle, il n'a rien pour s'authentifier, et le gabarit ne sait pas le rendre.
        if (identity == null) {
            throw StandardErrorCodes.MISSING_PARAMETER.wrapAsException("identity_id");
        }

        Job newJob = lowCodeTranslation(job, options);

        root.put("job", newJob);
        // L'init-container low-code : 501 tant que GRAAL_RUNTIME_IMAGE_LOWCODE n'est pas posée.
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
                // 2026-10-27 : le code exporté (src/code.py ; duckdb : lanceur figé + pipeline.sql) suit le
                // chemin des jobs python, dans l'image polars-duckdb (httpfs préinstallée, aucun téléchargement).
                PythonOptions exportOptions = new PythonOptions();
                exportOptions.setDockerImage(this.runtimeImageResolver.require(RuntimeImageResolver.POLARS_DUCKDB));
                exportOptions.setInstanceType(options.getInstanceType());
                exportOptions.setFile("src/code.py");
                newJob.setOptions(exportOptions);

                prePython(kubernetesClient, tenant, namespace, root, target);
                break;
            case "flink":
                // Lot L04 : FlinkPipeline.java compilé par les init-containers (jars de l'image flink, javac
                // de l'image spark), puis lancé en Flink LOCAL (un pod) — LowCodeLanguages.RUNNABLE_MODES.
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
                // Lot L04 : SparkPipeline.java compilé par le javac de l'image spark (init-container), puis
                // spark-submit --class SparkPipeline en mode local, comme pyspark.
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
                // Lot L04 : le code Beam PYTHON généré (src/code.py), DirectRunner, dans l'image beam-python.
                // Avant : un SparkRunner sur un beam.jar que rien ne construisait (dette 54).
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

    /** Le modèle de l'étape de compilation du low-code JVM ({@code low-code.yaml.ftl}, init-container {@code low-code-build}). */
    static final String LOWCODE_BUILD = "lowcodeBuild";
    /** Le jar que l'étape de compilation produit, relatif à {@code /workspace}. */
    static final String LOWCODE_JAR = "target/lowcode/pipeline.jar";

    /**
     * {@code mode} java ou flink : l'image qui compile (celle de Spark, la seule de runtime-images/ qui
     * porte un JDK, 17) et, pour Flink, celle dont les jars forment le classpath de compilation.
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

    /** Ray LOCAL (D1, v1.1) : une tête Ray dans le pod du Job ({@code ray start --head}), une ConfigMap. */
    private void preRay(KubernetesClient kubernetesClient, Tenant tenant, String
            namespace, Map<String, Object> root, KubernetesTarget target, Map<String, InstanceType> instanceTypes) {
        Job job = (Job) root.get("job");
        if (DistributedTraining.isDistributed(job.getOptions())) {
            // Ray RÉPARTI (number_workers >= 2) : un Job indexé, tête à l'index 0, workers aux autres (ADR 0048).
            createDistributedResources(kubernetesClient, this.freemarkerRenderer, root, namespace, instanceTypes, "ray.run.sh.yaml.ftl");
            return;
        }
        createLocalRuntimeResources(kubernetesClient, this.freemarkerRenderer, root, namespace, instanceTypes, "ray.run.sh.yaml.ftl");
    }

    /** La ConfigMap {@code run.sh} d'un gabarit, seule ressource avant le Job (hadoop-assess). */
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
        // Projet SAS : le mot de passe git (scellé dans le job) n'est ouvert qu'ici, pour le seul Secret du run
        // (GRAAL_GIT_PASSWORD, lu par secretKeyRef) — jamais dans le modèle, la spec ou une ConfigMap.
        boolean password = putGitPassword(tenant, job, key, root);
        root.put(SasRunModel.MODEL, SasRunModel.model(job, jobRun, libraries, password));

        // run.sh (et program.sas, si le job porte des lignes)
        ConfigMap runSh = kubernetesClient.configMaps().inNamespace(namespace)
                .load(this.freemarkerRenderer.renderFromTemplate("sas.run.sh.yaml.ftl", root))
                .item();
        kubernetesClient.configMaps().resource(runSh).create();
    }

    /**
     * Le mot de passe git d'un job ({@code sas}, {@code dlt} : {@link graal.systems.system.GitRepositories}), scellé dans
     * le job, ouvert ICI pour le seul Secret du run ({@code GRAAL_GIT_PASSWORD}, lu par secretKeyRef) — jamais dans le
     * modèle, la spec ou une ConfigMap. AJOUTÉ aux entrées déjà posées (les connexions liées, ADR 0109, passent avant
     * preRun : les remplacer les retirait du Secret du run). Vrai s'il y en a un.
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
            throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException("options.repository.password : illisible, à ressaisir");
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
     * ADR 0110 : un run {@code dlt}. Le dépôt est cloné par l'init-container {@code git-clone} de la plateforme
     * ({@code job.yaml.ftl}, image {@code graal.runtime.images.dlt} : 501 {@code runtime-image/dlt} sans elle), seul
     * porteur du mot de passe ; puis une seule ConfigMap ({@code run.sh}, {@link LocalRuntimeMode}) — RIEN d'autre.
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
     * ADR 0118 : un run {@code dbmate}. Le dépôt des migrations est cloné par l'init-container {@code git-clone}
     * (image dlt de la plateforme) ; le conteneur principal est l'image {@code graal.runtime.images.dbmate} (vide =
     * 501 {@code runtime-image/dbmate}). Une seule ConfigMap ({@code run.sh}).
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

        // Une infrastructure sans métadonnées (celle du seed k3d) : NullPointerException, run en 500
        // (mesuré sur k3d le 2026-09-29).
        Object historyServer = withTargetAndMetadata.getMetadata() == null ? null
                : withTargetAndMetadata.getMetadata().any().get("spark-history-server-url");
        jobRun.getMetadata().set("spark-history-server-url", historyServer == null ? null : historyServer.toString());

        prepareSparkDistributed(job, instanceTypes, key, namespace, root);
        createSparkLocalResources(kubernetesClient, this.freemarkerRenderer, job, libraries, root, namespace, instanceTypes);
    }

    /**
     * Spark DISTRIBUÉ (numberExecutors >= 2, ADR 0047 ; hive et apachesqoop depuis l'ADR 0105, lot H7) : le modèle
     * AVANT le rendu de run.sh. Le Secret du run portera le secret de spark.authenticate de CE run ; il existe donc,
     * même sans identité.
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
     * Spark DISTRIBUÉ (2026-10-10, F4.1, ADR 0047) : le Service sans IP, le Job du master et le Job indexé
     * des workers du run, rendus par {@code spark.distributed.yaml.ftl}, créés APRÈS le Job du driver et
     * possédés par lui. Rien d'autre (ni Secret, ni SA, ni RoleBinding, ni CRD). Statique pour
     * {@code SparkDistributedRunObjectsTest}, qui le rejoue contre un apiserver simulé.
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
     * Spark LOCAL (décision D1, 2026-09-29 ; {@link SparkLocalMode}) : un seul pod, le Job de
     * {@code job.yaml.ftl}, et trois ConfigMaps — {@code run.sh}, {@code log4j.properties},
     * {@code log4j2.properties}. <strong>Rien d'autre</strong> : ni ConfigMap de pod templates (driver et
     * executors ne sont plus des pods), ni ServiceAccount, ni RoleBinding (le Role {@code graal-scheduler}
     * les interdit, règle 8), ni Secret {@code <clé>-secret} — il portait la constante {@code good} de
     * {@code spark.authenticate}, sans objet dans une seule JVM, et {@code graal-run} ne reçoit aucun
     * Secret hors celui du run (règle 9). Statique pour que {@code SparkLocalRunObjectsTest} le rejoue
     * contre un apiserver simulé qui refuse tout autre objet.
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
        // Plus de ConfigMap `run.sh` pour un job docker (2026-11-25, suite de #934) : AUCUN pod ne la montait — un job
        // docker, ponctuel (job.yaml.ftl, qui ne déclare plus le volume run-command-volume pour lui) comme continu
        // (pod.yaml.ftl), lance l'entrée de son image, ou `command` précédé du fragment des secrets, en ligne. Le gabarit
        // continuous.job.run.sh.yaml.ftl ne sert plus qu'aux bancs (ExampleRunScriptsTest) et aux goldens.
        // Règle 9 (backend/CLAUDE.md, ADR 0083) : jamais d'identifiant de registre PORTÉ PAR LE JOB. `credentials`
        // est refusé à la création du job (JobManager) ; un job écrit avant est ignoré : l'image privée se tire
        // avec `<clé>-pull`, créé depuis le secret de registre du LOCATAIRE (RegistryPullSecret).
        if (job.getOptions() instanceof DockerOptions docker && StringUtils.isNotEmpty(docker.getCredentials())) {
            log.warn("Job docker {} : credentials du job ignorés (règle 9), l'image {} se tire avec le secret de registre du locataire s'il en déclare un",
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
        return getTarget(tenant, jobRun.getInfrastructureId(), jobRun.getDeviceId())
                .flatMap(i -> {
                    if (graal.systems.system.DeviceModes.isAgent(i)) {
                        // ADR 0085 : le statut d'un run de device agent vient de ses événements, pas d'un apiserver.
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
     * Le ménage Kubernetes d'un PROJET qu'on supprime (2026-11-25, même défaut que {@code cleanForJob} avant #926) :
     * seulement les infrastructures et devices où les runs du projet ont tourné ({@code runs} : couples distincts de
     * {@code s_system.run}, {@code JobRepositoryAdapter#findRunTargetsByProject}), en parallèle, chacune bornée par
     * {@link #jobCleanupTimeout} (30 s). Une cible muette n'empêche plus la suppression du projet (202) : ses objets sont
     * nommés au journal en WARN et repris par l'action {@code clean-tenant} (leurs jobs n'existent plus en base). Avant,
     * TOUTES les cibles du locataire, sans borne : {@code DELETE /projects/{id}} dépassait 15 min sur la pile locale
     * (900 s mesurées le 2026-11-25), fabric8 épuisant ses essais sur chaque infrastructure au jeton expiré. Un run sans
     * infrastructure ni device garde le balayage de toutes (bornées). Suppression toujours bornée par {@code tenant_id} et
     * {@code project_id} ; cibles lues sous l'identité système du locataire, comme pour un job.
     */
    @Override
    public Mono<Void> cleanForProject(Tenant tenant, Project project, List<JobRun> runs) {
        Map<String, String> labels = new java.util.LinkedHashMap<>();
        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
        labels.put(KubernetesUtils.PROJECT_ID, project.getId());
        return cleanWhereRunsRan(tenant, new CleanupSubject("projet", "Projet", project.getId(), project.getName(), labels), runs);
    }

    /**
     * Délai du ménage d'un job ou d'un projet supprimé, PAR infrastructure ou device (2026-11-24). Au-delà, les objets
     * restants sont nommés au journal et laissés : l'action {@code clean-tenant} ({@link #cleanTarget}) les balaie quand la
     * cible répond de nouveau. Sans borne, une cible injoignable tenait {@code DELETE /jobs/{id}} ~15 min : fabric8 épuise
     * ses essais (10, en recul exponentiel depuis 100 ms : ~100 s par appel) pour chacun des six types, en série.
     */
    static final java.time.Duration JOB_CLEANUP_TIMEOUT = java.time.Duration.ofSeconds(30);
    /** {@link #JOB_CLEANUP_TIMEOUT}, réglable par les tests. */
    java.time.Duration jobCleanupTimeout = JOB_CLEANUP_TIMEOUT;

    /**
     * Le ménage Kubernetes d'un job qu'on supprime (2026-11-24, ADR 0114 précision du 2026-11-24) :
     * <ul>
     *   <li>seulement les infrastructures et devices où ses runs ont tourné ({@code run.infrastructure_id},
     *       {@code run.device_id}) — avant, TOUTES celles que le locataire voit, globales comprises, et la plus lente
     *       tenait la suppression ; un run sans l'une ni l'autre (ancien, jamais placé) garde le balayage de toutes ;</li>
     *   <li>en parallèle, chacune bornée par {@link #jobCleanupTimeout} : une cible injoignable n'empêche plus la
     *       suppression du job (contrat inchangé : 202), ses objets sont nommés au journal (labels, namespace) et
     *       laissés à l'action {@code clean-tenant}, qui supprime les objets d'un job inconnu.</li>
     * </ul>
     * Les infrastructures et les devices du locataire sont lus sous son identité SYSTÈME ({@link
     * graal.systems.core.SystemAuthentications#system}, bornée au locataire), pas sous celle de l'appelant (2026-11-25) :
     * filtrées par les droits de l'appelant, les listes écartaient en silence une cible où le job a tourné et que l'appelant
     * ne lit pas, et ses objets restaient. Le droit de supprimer le job a été décidé avant ; la suppression reste bornée par
     * les labels {@code tenant_id}, {@code project_id} et {@code job_id} du job.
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
     * Ce qu'on supprime (un job, un projet) : son nom au journal et les labels qui BORNENT la suppression. Ceux du journal
     * des objets laissés sont le locataire et l'objet supprimé ({@code tenant_id=…, job_id=…} ou {@code project_id=…}).
     */
    record CleanupSubject(String kind, String title, String id, String name, Map<String, String> labels) {

        String leftLabels() {
            String own = "job".equals(this.kind) ? KubernetesUtils.JOB_ID : KubernetesUtils.PROJECT_ID;
            return KubernetesUtils.TENANT_ID + "=" + this.labels.get(KubernetesUtils.TENANT_ID) + ", " + own + "=" + this.labels.get(own);
        }
    }

    /** {@link #cleanForJob} et {@link #cleanForProject} : les cibles des runs, en parallèle, chacune bornée. */
    private Mono<Void> cleanWhereRunsRan(Tenant tenant, CleanupSubject subject, List<JobRun> runs) {
        List<JobRun> known = runs == null ? List.of() : runs;
        Set<String> infrastructureIds = known.stream().map(JobRun::getInfrastructureId).filter(StringUtils::isNotBlank)
                .collect(Collectors.toCollection(TreeSet::new));
        Set<String> deviceIds = known.stream().map(JobRun::getDeviceId).filter(StringUtils::isNotBlank)
                .collect(Collectors.toCollection(TreeSet::new));
        boolean everywhere = known.stream().anyMatch(r -> StringUtils.isBlank(r.getInfrastructureId()) && StringUtils.isBlank(r.getDeviceId()));
        if (!everywhere && infrastructureIds.isEmpty() && deviceIds.isEmpty()) {
            log.debug("Ménage du {} {} : aucun run placé, rien à supprimer dans Kubernetes", subject.kind(), subject.id());
            return Mono.empty();
        }
        // Mono.when, pas Mono.zip : zip ANNULE les autres sources dès qu'une Mono<Void> se termine
        // vide — la liste des devices (souvent vide) finissait d'abord, et le ménage des
        // infrastructures était annulé avant d'avoir rien supprimé (DELETE /jobs sur dev, 2026-10-02).
        // Les infrastructures et devices du LOCATAIRE, sous son identité système (2026-11-25) : une liste filtrée par les
        // droits de l'appelant écartait en silence une cible où le job a tourné et que l'appelant ne lit pas.
        return Mono.when(
                asTenantSystem(tenant, this.infrastructureManagerInputPort.findInfrastructures(tenant))
                        .filter(i -> everywhere || infrastructureIds.contains(i.getId()))
                        .collectList()
                        .flatMap(found -> {
                            warnUnmatched(subject, "infrastructure", everywhere, infrastructureIds, found.stream().map(Infrastructure::getId).toList());
                            return Flux.fromIterable(found)
                                    .flatMap(i -> cleanBounded(tenant, subject, "l'infrastructure", i.getId(), i.getName(), (KubernetesTarget) i.getTarget()))
                                    .then();
                        }),
                deviceIds.isEmpty() && !everywhere ? Mono.empty() : asTenantSystem(tenant, this.deviceManagerInputPort.findAllDevices(tenant))
                        .filter(d -> everywhere || deviceIds.contains(d.getId()))
                        .collectList()
                        .flatMap(found -> {
                            warnUnmatched(subject, "device", everywhere, deviceIds, found.stream().map(Device::getId).toList());
                            return Flux.fromIterable(found)
                                    // ADR 0027 : un appareil enrole qui n'a pas encore pose son kubeconfig n'a rien a nettoyer.
                                    // ADR 0085 : un device en mode agent n'a ni apiserver ni kubeconfig ; son ménage passe par ses commandes.
                                    .filter(d -> d.getTarget() instanceof KubernetesTarget && !graal.systems.system.DeviceModes.isAgent(d))
                                    // Revue sécurité de K4 (2026-11-25) : l'adresse de l'apiserver rejouée, comme avant un run.
                                    .filter(d -> deviceReachable(d, "Ménage du " + subject.kind() + " " + subject.id()))
                                    .flatMap(d -> cleanBounded(tenant, subject, "le device", d.getId(), d.getName(), (KubernetesTarget) d.getTarget()))
                                    .then();
                        })
        ).then();
    }

    /** {@code targets}, lu sous l'identité système du locataire ({@link #cleanForJob}). */
    private <T> Flux<T> asTenantSystem(Tenant tenant, Flux<T> targets) {
        return targets.contextWrite(org.springframework.security.core.context.ReactiveSecurityContextHolder.withAuthentication(
                graal.systems.core.SystemAuthentications.system(tenant.getId(), this.issuers)));
    }

    /** L'origine de Keycloak, pour l'identité système du locataire ({@link #cleanForJob}). Vide : l'origine interne. */
    @Setter
    @Value("${keycloak.issuers:}")
    private String issuers;

    /**
     * Une cible où un run du job (ou du projet) a tourné ({@code run.infrastructure_id}, {@code run.device_id}) et qui n'est
     * plus parmi celles du locataire (supprimée, ou privée retirée) : ses objets ne sont pas supprimés ici, on le dit
     * (2026-11-25).
     */
    private static void warnUnmatched(CleanupSubject subject, String kind, boolean everywhere, Set<String> wanted, List<String> found) {
        if (everywhere) {
            return;
        }
        Set<String> missing = new TreeSet<>(wanted);
        found.forEach(missing::remove);
        if (!missing.isEmpty()) {
            log.warn("Ménage du {} {} ({}) : {} {} des runs introuvable(s) pour le locataire — objets Kubernetes possiblement laissés "
                    + "(labels {}), non supprimés ici", subject.kind(), subject.id(), subject.name(), kind, missing, subject.leftLabels());
        }
    }

    private Mono<Void> cleanBounded(Tenant tenant, CleanupSubject subject, String kind, String id, String name, KubernetesTarget target) {
        log.info("Ménage du {} {} sur {} {} (Jobs, pods, ConfigMaps de tous ses runs)", subject.kind(), subject.id(), kind, id);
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
                            ? "pas de réponse en " + this.jobCleanupTimeout.toSeconds() + " s" : String.valueOf(error.getMessage());
                    // Les objets restants, nommés : le job (ou le projet) est supprimé quand même (le contrat ne change pas).
                    log.warn("{} {} ({}) supprimé, objets Kubernetes LAISSÉS sur {} {} ({}) : namespace {}, labels {} "
                                    + "(Jobs, Deployments, Services, ConfigMaps, NetworkPolicies, pods) — {} ; l'action clean-tenant les supprime quand la cible répond",
                            subject.title(), subject.id(), subject.name(), kind, id, name, namespace, subject.leftLabels(), cause);
                    log.debug("Cause du ménage incomplet du {} {} sur {} {}", subject.kind(), subject.id(), kind, id, error);
                    return Mono.empty();
                });
    }

    private Mono<Void> cleanOnTarget(Tenant tenant, CleanupSubject subject, KubernetesTarget target) {
        return this.kubernetesClientFactory.usingKubeClientWhen(target, kubernetesClient -> {
            String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
            // En erreur si un type reste (cible injoignable) : cleanBounded nomme alors les objets laissés.
            return this.kubernetesUtils.deleteResourcesWithLabelsOrFail(kubernetesClient, namespace, new HashMap<>(subject.labels()));
        });
    }

    @Override
    public Mono<Void> cleanForRun(Tenant tenant, Job job, JobRun jobRun) {
        if (StringUtils.isNotBlank(jobRun.getInfrastructureId())) {
            return this.infrastructureManagerInputPort.findInfrastructureById(tenant, jobRun.getInfrastructureId())
                    .switchIfEmpty(Mono.fromRunnable(() -> log.warn("Ménage du run {} : infrastructure {} introuvable, rien supprimé", jobRun.getId(), jobRun.getInfrastructureId())))
                    .flatMap(i -> {
                        log.info("Ménage du run {} sur l'infrastructure {} (Job, pods, ConfigMaps…)", jobRun.getId(), i.getId());
                        KubernetesTarget target = (KubernetesTarget) i.getTarget();
                        return cleanForRun(tenant, job, jobRun, target)
                                .onErrorResume(error -> {
                                    log.warn("Can not clean target for run {}/{} on {}/{}", jobRun.getId(), jobRun.getName(), i.getId(), i.getName(), error);
                                    return Mono.just(false).then();
                                });
                    });
        } else if (StringUtils.isNotBlank(jobRun.getDeviceId())) {
            return this.deviceManagerInputPort.findDeviceById(tenant, jobRun.getDeviceId())
                    .filter(d -> d.getTarget() instanceof KubernetesTarget)
                    .filter(d -> deviceReachable(d, "Ménage du run " + jobRun.getId()))
                    .flatMap(i -> {
                        log.debug("Delete for run {}/{} on {}/{}", jobRun.getId(), jobRun.getName(), i.getId(), i.getName());
                        KubernetesTarget target = (KubernetesTarget) i.getTarget();
                        return cleanForRun(tenant, job, jobRun, target)
                                .onErrorResume(error -> {
                                    log.warn("Can not clean target for run {}/{} on {}/{}", jobRun.getId(), jobRun.getName(), i.getId(), i.getName(), error);
                                    return Mono.just(false).then();
                                });
                    });
        }
        log.warn("Ménage du run {} : ni infrastructure ni device, rien supprimé", jobRun.getId());
        return Mono.just(false).then();
    }
    private Mono<Void> cleanForRun(Tenant tenant, Job job, JobRun jobRun, KubernetesTarget target) {
        return this.kubernetesClientFactory.usingKubeClientWhen(target, kubernetesClient -> {
            String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
            Map<String, String> labels = new HashMap<>();
            labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
            labels.put(KubernetesUtils.PROJECT_ID, job.getProjectId());
            labels.put(KubernetesUtils.JOB_ID, job.getId());
            labels.put(KubernetesUtils.RUN_ID, jobRun.getId());
            return this.kubernetesUtils.deleteResourcesWithLabels(kubernetesClient, namespace, labels);
        });
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, Job job, JobRun jobRun, String cursor) {
        // Curseur illisible : erreur de l'appelant (400), levée avant tout appel à Kubernetes.
        LogCursor position;
        try {
            position = LogCursor.parse(cursor);
        } catch (RuntimeException e) {
            return Mono.error(StandardErrorCodes.INVALID_LOG_CURSOR.wrapAsException(e.getMessage()));
        }
        return getTarget(tenant, jobRun.getInfrastructureId(), jobRun.getDeviceId())
                .flatMap(i -> {
                    KubernetesTarget target = (KubernetesTarget) i.getTarget();
                    String key = Utils.sig40(job.getId(), jobRun.getId());
                    String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                    return this.kubernetesClientFactory.usingKubeClientWhen(target, kubernetesClient -> Blocking.call(() -> {
                        // Tous les pods du run (membres Spark/Flink, conteneurs YARN compris), comme journal().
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
                                    case "unseal.properties":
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
     * Délai de l'action {@code clean-tenant} PAR cible (2026-11-24) : c'est elle qui supprime les objets qu'un
     * {@code DELETE /jobs/{id}} a dû laisser sur une cible injoignable ({@link #cleanForJob}) ; une cible encore muette
     * ne la tient plus ~15 min, elle est nommée au journal et sautée.
     */
    @Value("${graal.system.orphan-sweep.target-timeout:PT60S}")
    java.time.Duration targetCleanupTimeout = java.time.Duration.ofSeconds(60);

    /** Plancher de {@link #orphanMinAge} : une valeur plus basse est relevée (et dite au journal). */
    static final java.time.Duration ORPHAN_MIN_AGE_FLOOR = java.time.Duration.ofMinutes(15);

    /**
     * Âge minimal d'un objet pour que le ménage des orphelins ({@code clean-tenant} et son balayage périodique) le
     * considère (revue sécurité de K4, 2026-11-25, MAJEUR) : PT1H par défaut, jamais moins de 15 min. La ligne d'un run
     * est écrite dans la MÊME transaction R2DBC que la création de ses objets ({@code JobManager#createRunForJob}) et
     * n'est visible qu'au commit, APRÈS eux : un passage dans cette fenêtre voyait un run « inconnu » et supprimait le Job,
     * les ConfigMaps, les NetworkPolicies et les pods d'un run qui démarre. La fenêtre n'a pas de borne écrite : chaque
     * appel à l'apiserver peut durer ~100 s (fabric8 : 10 essais en recul exponentiel), un run en fait une dizaine en
     * série (Secret, ConfigMaps, NetworkPolicies, Job, secret de pull), plus l'attente d'un KDC géré (≤ 60 s) — un
     * quart d'heure dans le pire cas mesurable, d'où une heure.
     */
    @Value("${graal.system.orphan-sweep.min-age:PT1H}")
    java.time.Duration orphanMinAge = java.time.Duration.ofHours(1);

    /** L'horloge du ménage des orphelins ; réglable par les tests. */
    java.time.Clock orphanClock = java.time.Clock.systemUTC();

    /**
     * L'heure de l'apiserver d'une cible (revue sécurité de K2/K4, 2026-11-25, mineur 2) : l'âge d'un objet se mesure à
     * l'horloge qui a posé sa {@code creationTimestamp}. Un apiserver de device en retard d'une heure sur graal-api
     * faisait passer un run EN CRÉATION pour un orphelin d'une heure. Réglable par les tests.
     */
    java.util.function.Function<KubernetesClient, Optional<Instant>> apiserverClock = KubernetesUtils::apiserverTime;

    /**
     * L'instant du ménage d'une cible : le PLUS ANCIEN de l'heure de graal-api et de celle de l'apiserver — un objet
     * n'est vieux que s'il l'est pour les deux horloges (apiserver en retard : son heure ; en avance : celle de graal-api,
     * le ménage attend). Heure de l'apiserver illisible : la cible est refusée (erreur, nommée par l'appelant).
     */
    static Instant orphanNow(Instant graalNow, Optional<Instant> apiserverNow, java.time.Duration minAge, String tenantId) {
        if (apiserverNow.isEmpty()) {
            throw new IllegalStateException("heure de l'apiserver illisible : l'âge des objets ne se mesure pas, cible sautée");
        }
        java.time.Duration skew = java.time.Duration.between(apiserverNow.get(), graalNow).abs();
        if (skew.compareTo(minAge.dividedBy(2)) > 0) {
            log.warn("clean-tenant {} : l'horloge de l'apiserver est décalée de {} s sur celle de graal-api ; l'âge des objets se mesure à la plus ancienne",
                    tenantId, skew.toSeconds());
        }
        return graalNow.isBefore(apiserverNow.get()) ? graalNow : apiserverNow.get();
    }

    java.time.Duration effectiveOrphanMinAge() {
        java.time.Duration configured = this.orphanMinAge;
        if (configured == null || configured.compareTo(ORPHAN_MIN_AGE_FLOOR) < 0) {
            log.warn("graal.system.orphan-sweep.min-age={} relevé à {} (plancher : un run en création n'est jamais visé)",
                    configured, ORPHAN_MIN_AGE_FLOOR);
            return ORPHAN_MIN_AGE_FLOOR;
        }
        return configured;
    }

    /**
     * Où un device a le droit d'envoyer graal-api (ADR 0027) : rejouée avant le ménage d'un device (revue sécurité de K4,
     * 2026-11-25), comme avant chaque run ({@code JobManager#deviceReadyForRun}) — la liste blanche a pu changer depuis
     * l'écriture du kubeconfig. Sans politique (contexte mal monté), aucun device n'est joint.
     */
    private graal.systems.system.domain.DeviceApiserverPolicy deviceApiserverPolicy;

    @Autowired(required = false)
    public void setDeviceApiserverPolicy(graal.systems.system.domain.DeviceApiserverPolicy deviceApiserverPolicy) {
        this.deviceApiserverPolicy = deviceApiserverPolicy;
    }

    /** Un device dont le kubeconfig vise une adresse permise ; sinon nommé au journal et sauté. */
    boolean deviceReachable(Device device, String why) {
        KubernetesTarget target = (KubernetesTarget) device.getTarget();
        Optional<String> refusal = this.deviceApiserverPolicy == null
                ? Optional.of("no device apiserver policy in this process")
                : this.deviceApiserverPolicy.violation(target.getKubeconfig());
        refusal.ifPresent(r -> log.warn("{} : device {} ({}) sauté, apiserver refusé — {}", why, device.getId(), device.getName(), r));
        return refusal.isEmpty();
    }

    @Override
    public Mono<Void> cleanTarget(Tenant tenant) {
        return cleanTarget(tenant, candidate -> true);
    }

    @Override
    public Mono<Void> cleanTarget(Tenant tenant, java.util.function.Predicate<String> confirmed) {
        return this.infrastructureManagerInputPort.findInfrastructures(tenant)
                // Une infrastructure sans cible Kubernetes n'a rien à nettoyer (le ménage périodique, 2026-11-25, passe sur
                // tous les locataires : un transtypage raté arrêtait le balayage du locataire entier).
                .filter(i -> i.getTarget() instanceof KubernetesTarget)
                .flatMap(i -> {
                    KubernetesTarget target = (KubernetesTarget) i.getTarget();
                    return cleanOneTarget(tenant, target, confirmed)
                            .timeout(this.targetCleanupTimeout)
                            .onErrorResume(error -> {
                                log.warn("clean-tenant {} : infrastructure {} ({}) sautée — {}", tenant.getId(), i.getId(), i.getName(),
                                        error instanceof java.util.concurrent.TimeoutException
                                                ? "pas de réponse en " + this.targetCleanupTimeout.toSeconds() + " s" : String.valueOf(error.getMessage()));
                                return Mono.empty();
                            });
                })
                .collectList()
                .then(this.deviceManagerInputPort.findAllDevices(tenant)
                        // ADR 0027 : un appareil enrole qui n'a pas encore pose son kubeconfig n'a rien a nettoyer.
                        // ADR 0085 : un device en mode agent n'a ni apiserver ni kubeconfig ; son ménage passe par ses commandes.
                        .filter(d -> d.getTarget() instanceof KubernetesTarget && !graal.systems.system.DeviceModes.isAgent(d))
                        .filter(d -> deviceReachable(d, "clean-tenant " + tenant.getId()))
                        .flatMap(i -> {
                            KubernetesTarget target = (KubernetesTarget) i.getTarget();
                            return cleanOneTarget(tenant, target, confirmed)
                                    .timeout(this.targetCleanupTimeout)
                                    .onErrorResume(error -> {
                                        log.warn("clean-tenant {} : device {} ({}) sauté — {}", tenant.getId(), i.getId(), i.getName(),
                                                error instanceof java.util.concurrent.TimeoutException
                                                        ? "pas de réponse en " + this.targetCleanupTimeout.toSeconds() + " s" : String.valueOf(error.getMessage()));
                                        return Mono.empty();
                                    });
                        })
                        .collectList())
                .then();
    }

    /** La clé d'un candidat du ménage, pour la mémoire du balayage périodique : run {@code *} = le job entier. */
    static String orphanKey(Tenant tenant, String namespace, String jobId, String runId) {
        return tenant.getId() + "/" + namespace + "/" + jobId + "/" + (runId == null ? "*" : runId);
    }

    private Mono<Void> cleanOneTarget(Tenant tenant, KubernetesTarget target, java.util.function.Predicate<String> confirmed) {
        return this.kubernetesClientFactory.usingKubeClientWhen(target, kubernetesClient -> {
            java.time.Duration minAge = effectiveOrphanMinAge();
            // Revue K2/K4, mineur 2 : l'âge se mesure aussi à l'heure de l'apiserver de la cible (en-tête Date).
            return graal.systems.core.reactive.Blocking.call(() -> this.apiserverClock.apply(kubernetesClient))
                    .map(apiserverNow -> orphanNow(this.orphanClock.instant(), apiserverNow, minAge, tenant.getId()))
                    .flatMap(now -> cleanOneTarget(tenant, target, confirmed, kubernetesClient, minAge, now));
        });
    }

    private Mono<Void> cleanOneTarget(Tenant tenant, KubernetesTarget target, java.util.function.Predicate<String> confirmed,
                                      KubernetesClient kubernetesClient, java.time.Duration minAge, Instant now) {
            java.util.concurrent.atomic.AtomicInteger recent = new java.util.concurrent.atomic.AtomicInteger();

            // Les objets DE CE LOCATAIRE (tenant_id) portant job_id et run_id : le namespace des runs est partagé par tous les
            // locataires d'une infrastructure globale (revue sécurité du 2026-11-25 : ceux des autres étaient supprimés).
            // Les objets RÉCENTS sont ignorés (revue sécurité de K4, 2026-11-25) : ceux d'un run dont la ligne n'est pas
            // encore validée. Un run n'est visé que par un objet plus vieux que minAge ; ses objets récents partent avec lui.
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
                log.debug("Found {} jobs ({} objet(s) de moins de {} ignoré(s))", r.size(), recent.get(), minAge);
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
                                    // Un job en échec n'arrête plus le ménage des autres (2026-11-24).
                                    .onErrorResume(error -> {
                                        log.warn("clean-tenant {} : job {} dans {} non nettoyé — {}", tenant.getId(), jobId, namespace, error.getMessage());
                                        return Mono.empty();
                                    });
                        }).then();
            });
    }

    /** Le candidat passe {@code confirmed} ; sinon il est laissé à ce passage, et dit. */
    private static boolean confirmed(java.util.function.Predicate<String> confirmed, Tenant tenant, String namespace, String jobId, String runId) {
        if (confirmed.test(orphanKey(tenant, namespace, jobId, runId))) {
            return true;
        }
        log.info("clean-tenant {} : {} {} inconnu dans {} pour la première fois, supprimé au passage suivant s'il l'est encore",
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
                            // flatMap, pas map : les Mono de suppression n'étaient jamais souscrits (revue du 2026-09-28).
                            .fromStream(runIds.stream())
                            .filter(runId -> confirmed(confirmed, tenant, namespace, job.getId(), runId))
                            .flatMap(runId -> deleteRunResources(kubernetesClient, namespace, tenant, job, runId))
                            .then(Mono.just(job));
                });
    }

    /**
     * Les objets d'un job inconnu du locataire : bornés par {@code tenant_id} (revue sécurité du 2026-11-25). Le seul
     * {@code job_id} visait aussi les objets d'un autre locataire du namespace partagé ; le projet d'un job disparu
     * n'est pas connu ici.
     */
    private Mono<Job> deleteJobResources(KubernetesClient kubernetesClient, String namespace, Tenant tenant, String jobId) {
        Map<String, String> labels = new HashMap<>();
        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
        labels.put(KubernetesUtils.JOB_ID, jobId);
        log.warn("Cleaning unreferenced JobId {} of tenant {}", jobId, tenant.getId());
        // Plus de `serviceAccounts().withName(<job>-sa).delete()` (2026-11-24) : plus rien ne crée ce compte (prepareJob,
        // R2.3), le Role graal-scheduler n'accorde pas sa suppression — le 403, levé sur le fil de la chaîne, arrêtait le
        // ménage de clean-tenant avant les objets du job, ceux que DELETE /jobs laisse sur une cible injoignable.
        return this.kubernetesUtils.deleteResourcesWithLabels(kubernetesClient, namespace, labels).then(Mono.empty());
    }

    /** Les objets d'un run inconnu d'un job connu : bornés par {@code tenant_id} et, s'il est connu, {@code project_id}. */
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
     * Le {@code securityContext} de CONTENEUR exige par PSA {@code restricted} — la contrepartie
     * Java de la macro {@code containerSecurityContext} de {@code templates/securitycontext.ftl}.
     *
     * <p>{@code allowPrivilegeEscalation} et {@code capabilities.drop} <strong>ne sont pas
     * heritables du pod</strong> : ils doivent etre poses sur chaque conteneur ET chaque
     * init-container. Les gabarits FreeMarker le font depuis le S3 ; les <strong>cinq</strong>
     * conteneurs construits ICI, en Java, ne le faisaient pas — ils echappaient donc aussi au
     * {@code TemplateComplianceTest}, qui ne lit que les gabarits.</p>
     *
     * <p>Mesure du 2026-09-26 sur k3d, en lancant le job de demonstration (qui tire son code de
     * S3, donc passe par l'init-container {@code prepare-s3}) :</p>
     * <pre>
     *   Warning FailedCreate  pods "…-job-bc629" is forbidden: violates PodSecurity
     *   "restricted:latest": allowPrivilegeEscalation != false (container "prepare-s3" must set
     *   securityContext.allowPrivilegeEscalation=false), unrestricted capabilities (container
     *   "prepare-s3" must set securityContext.capabilities.drop=["ALL"])
     * </pre>
     * <p>Le Job restait {@code Running} <strong>sans aucun pod</strong>, et le run restait
     * {@code running} pour toujours : rien dans l'API ne disait pourquoi. C'est l'acte 4 de la
     * demonstration. Invisible jusque-la parce que le run du smoke n'a pas de bibliotheque S3 et
     * n'a donc pas d'init-container.</p>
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

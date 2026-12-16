package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.AdoptOptions;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyBuilder;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyIngressRule;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyIngressRuleBuilder;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyPeer;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyPeerBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.utils.Serialization;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Un cluster Zalando ({@code postgresql.acid.zalan.do}) ADOPTÉ (ADR 0119) : une copie en STANDBY du cluster d'un
 * locataire, créée par graal-api dans le namespace de l'infrastructure, qui rejoue l'archive WAL-G de la source par
 * {@code spec.standby.s3_wal_path}. Jamais un accès à la source : ni réseau vers ses pods, ni objet de son namespace.
 *
 * <p>Pur côté Kubernetes : chaque méthode reçoit un client et un namespace, l'appelant (l'adaptateur) fait le
 * {@code subscribeOn} et la règle d'admission de l'infrastructure. Le nom du cluster est celui de l'entrepôt
 * ({@code dw-<sig40>}) : l'opérateur exige le préfixe {@code <teamId>-}, et son Service maître porte ce même nom, donc
 * l'hôte de l'entrepôt ne change pas.</p>
 */
final class ZalandoAdoptedCluster {

    static final String TEAM_ID = "dw";
    static final ResourceDefinitionContext CONTEXT = new ResourceDefinitionContext.Builder()
            .withGroup("acid.zalan.do").withVersion("v1").withKind("postgresql").withPlural("postgresqls").withNamespaced(true).build();

    /** Les clés du secret du locataire (JSON), lues par le gestionnaire. */
    static final String S3_ACCESS_KEY = "s3_access_key";
    static final String S3_SECRET_KEY = "s3_secret_key";
    static final String POSTGRES_PASSWORD = "postgres_password";
    static final String STANDBY_PASSWORD = "standby_password";

    /** Majeure d'un cluster adopté sans {@code source_version} ni majeure lisible dans {@code s3_wal_path} (ADR 0119, PostgreSQL 18). */
    static final String DEFAULT_VERSION = "18";
    /** Spilo range l'archive d'une majeure sous {@code .../wal/<majeure>}. */
    static final Pattern WAL_PATH_VERSION = Pattern.compile("/wal/([0-9]{1,2})/?$");
    static final int STANDBY_INSTANCES = 1;
    static final int PRIMARY_INSTANCES = 2;

    static final Pattern S3_WAL_PATH = Pattern.compile("^s3://[a-z0-9][a-z0-9.-]{1,61}[a-z0-9](/[A-Za-z0-9._/=-]{0,500})?$");
    static final Pattern VERSION = Pattern.compile("^(1[0-9]|[0-9])$");
    static final Pattern REGION = Pattern.compile("^[a-z0-9-]{1,32}$");
    /**
     * Les réglages qu'un hot standby doit avoir au moins égaux à ceux de la source (sinon PostgreSQL refuse de rejouer, ou
     * Patroni réclame un redémarrage à chaque synchro). Liste fermée : rien d'autre ne passe de la requête au CR.
     */
    static final java.util.Set<String> PARAMETERS = java.util.Set.of("max_connections", "max_worker_processes", "max_wal_senders",
            "max_prepared_transactions", "max_locks_per_transaction");
    static final Pattern PARAMETER_VALUE = Pattern.compile("^[0-9]{1,6}$");

    /** Au plus ce nombre de namespaces clients (ADR 0119, 2026-12-10). */
    static final int MAX_CLIENT_NAMESPACES = 5;
    static final Pattern NAMESPACE = Pattern.compile("^[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?$");
    /** Suffixe d'environnement du Secret de sauvegarde ({@code <cluster>-walg-<env>}, rôle {@code postgres-walg-bucket}). */
    static final Pattern BACKUP_ENV = Pattern.compile("^[a-z0-9]{1,16}$");
    /** Les clés que le Secret de sauvegarde porte, et les variables de Spilo qu'elles deviennent (mêmes noms). */
    static final List<String> BACKUP_KEYS = List.of("WAL_S3_BUCKET", "AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY");
    /** Jamais ouverts à la base, sans exception : les namespaces du système (et {@code kube-*}). */
    static final java.util.Set<String> FORBIDDEN_CLIENT_NAMESPACES = java.util.Set.of("kube-system", "kube-public", "kube-node-lease", "default");

    private ZalandoAdoptedCluster() {
    }

    /** Le secret des clés S3 de l'archive (lues par {@code secretKeyRef} dans le pod). */
    static String s3SecretName(String clusterName) {
        return clusterName + "-s3";
    }

    /** Les Secrets que l'opérateur réutilise s'ils existent : {@code <role>.<cluster>.credentials.postgresql.acid.zalan.do}. */
    static String roleSecretName(String role, String clusterName) {
        return role + "." + clusterName + ".credentials.postgresql.acid.zalan.do";
    }

    /** Refuse une option mal formée AVANT tout secret et tout objet ; {@code null} = valide. */
    static String refusal(AdoptOptions adopt) {
        return refusal(adopt, null, null);
    }

    /**
     * {@link #refusal(AdoptOptions)} et, pour {@code client_namespaces}, le namespace de la plateforme et celui des runs du
     * locataire (jamais ouverts : ils ont leurs propres règles). Nul = non contrôlé.
     */
    static String refusal(AdoptOptions adopt, String platformNamespace, String runNamespace) {
        if (adopt == null) {
            return "options.adopt is required";
        }
        if (adopt.getCredentialsSecretId() == null || adopt.getCredentialsSecretId().isBlank()) {
            return "adopt.credentials_secret_id is required";
        }
        if (adopt.getS3WalPath() == null || !S3_WAL_PATH.matcher(adopt.getS3WalPath()).matches()) {
            return "adopt.s3_wal_path must be s3://<bucket>[/<prefix>]";
        }
        String endpoint = adopt.getS3Endpoint();
        if (endpoint != null && !endpoint.isBlank()) {
            try {
                URI uri = URI.create(endpoint.trim());
                if (!("https".equals(uri.getScheme()) || "http".equals(uri.getScheme())) || uri.getHost() == null || uri.getUserInfo() != null) {
                    return "adopt.s3_endpoint must be an http(s) URL without credentials";
                }
            } catch (IllegalArgumentException e) {
                return "adopt.s3_endpoint must be an http(s) URL without credentials";
            }
        }
        if (adopt.getS3Region() != null && !adopt.getS3Region().isBlank() && !REGION.matcher(adopt.getS3Region()).matches()) {
            return "adopt.s3_region is invalid";
        }
        if (adopt.getSourceVersion() != null && !adopt.getSourceVersion().isBlank() && !VERSION.matcher(adopt.getSourceVersion()).matches()) {
            return "adopt.source_version must be a PostgreSQL major version";
        }
        String fromPath = walPathVersion(adopt.getS3WalPath());
        if (fromPath != null && adopt.getSourceVersion() != null && !adopt.getSourceVersion().isBlank()
                && !fromPath.equals(adopt.getSourceVersion().trim())) {
            return "adopt.source_version (" + adopt.getSourceVersion().trim() + ") is not the major of adopt.s3_wal_path (" + fromPath
                    + "): a standby has the major of its source";
        }
        if (adopt.getParameters() != null) {
            for (Map.Entry<String, String> p : adopt.getParameters().entrySet()) {
                if (!PARAMETERS.contains(p.getKey())) {
                    return "adopt.parameters: only " + new java.util.TreeSet<>(PARAMETERS) + " are accepted";
                }
                if (p.getValue() == null || !PARAMETER_VALUE.matcher(p.getValue().trim()).matches()) {
                    return "adopt.parameters." + p.getKey() + " must be a positive integer";
                }
            }
        }
        return clientNamespacesRefusal(adopt.getClientNamespaces(), platformNamespace, runNamespace);
    }

    /** Les namespaces clients : au plus 5, label DNS-1123, sans doublon, jamais un namespace du système, de la plateforme ou des runs. */
    static String clientNamespacesRefusal(List<String> namespaces, String platformNamespace, String runNamespace) {
        if (namespaces == null) {
            return null;
        }
        if (namespaces.size() > MAX_CLIENT_NAMESPACES) {
            return "adopt.client_namespaces accepts at most " + MAX_CLIENT_NAMESPACES + " namespaces";
        }
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String ns : namespaces) {
            if (ns == null || !NAMESPACE.matcher(ns).matches()) {
                return "adopt.client_namespaces: each entry must be a namespace name (DNS-1123 label)";
            }
            if (FORBIDDEN_CLIENT_NAMESPACES.contains(ns) || ns.startsWith("kube-")) {
                return "adopt.client_namespaces: the namespace " + ns + " is a system namespace";
            }
            if (ns.equals(platformNamespace)) {
                return "adopt.client_namespaces: the namespace " + ns + " is the platform's";
            }
            if (ns.equals(runNamespace)) {
                return "adopt.client_namespaces: the namespace " + ns + " is the run namespace (the runs of the tenant already join the cluster)";
            }
            if (!seen.add(ns)) {
                return "adopt.client_namespaces: the namespace " + ns + " is given twice";
            }
        }
        return null;
    }

    static String versionOf(AdoptOptions adopt) {
        return versionOf(adopt, DEFAULT_VERSION);
    }

    /** La majeure que le chemin d'archive de Spilo porte ({@code .../wal/17}), {@code null} si le chemin n'en porte pas. */
    static String walPathVersion(String s3WalPath) {
        if (s3WalPath == null) {
            return null;
        }
        java.util.regex.Matcher m = WAL_PATH_VERSION.matcher(s3WalPath.trim());
        return m.find() ? m.group(1) : null;
    }

    /**
     * La majeure du cluster. Un standby rejoue l'archive de la source : sa majeure DOIT être celle de la source. Dans
     * l'ordre : {@code adopt.source_version} si elle est donnée ; sinon celle que porte {@code adopt.s3_wal_path}
     * ({@code .../wal/17}) ; sinon {@code defaultVersion} (réglage de l'exploitant,
     * {@code graal.datawarehouse.managed.zalando.default-version}), qui ne vaut donc que pour une archive sans majeure lisible.
     */
    static String versionOf(AdoptOptions adopt, String defaultVersion) {
        if (adopt.getSourceVersion() != null && !adopt.getSourceVersion().isBlank()) {
            return adopt.getSourceVersion().trim();
        }
        String fromPath = walPathVersion(adopt.getS3WalPath());
        if (fromPath != null) {
            return fromPath;
        }
        return defaultVersion == null || defaultVersion.isBlank() ? DEFAULT_VERSION : defaultVersion.trim();
    }

    /** Le CR : un standby de l'archive, jamais un {@code clone} ni un accès à la source. Aucune valeur secrète. */
    static Map<String, Object> clusterSpec(String name, String namespace, Map<String, String> labels, AdoptOptions adopt, String cpu,
                                           long memoryMi, String storageSize, String storageClass) {
        return clusterSpec(name, namespace, labels, adopt, cpu, memoryMi, storageSize, storageClass, null);
    }

    /**
     * {@code dockerImage} : l'image Spilo du cluster (celle de la source, depuis le registre de l'exploitant). Vide :
     * celle de l'opérateur, refusée par une admission qui n'admet que le registre de la plateforme (mesuré sur dev le
     * 2026-11-15 : {@code tenant-guardrails} refuse {@code ghcr.io/zalando/spilo-17}, CR en CreateFailed).
     */
    static Map<String, Object> clusterSpec(String name, String namespace, Map<String, String> labels, AdoptOptions adopt, String cpu,
                                           long memoryMi, String storageSize, String storageClass, String dockerImage) {
        return clusterSpec(name, namespace, labels, adopt, cpu, memoryMi, storageSize, storageClass, dockerImage, DEFAULT_VERSION);
    }

    /** {@code defaultVersion} : la majeure quand {@code adopt.source_version} est absente (voir {@link #versionOf(AdoptOptions, String)}). */
    static Map<String, Object> clusterSpec(String name, String namespace, Map<String, String> labels, AdoptOptions adopt, String cpu,
                                           long memoryMi, String storageSize, String storageClass, String dockerImage,
                                           String defaultVersion) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("teamId", TEAM_ID);
        if (dockerImage != null && !dockerImage.isBlank()) {
            spec.put("dockerImage", dockerImage.trim());
        }
        spec.put("numberOfInstances", STANDBY_INSTANCES);
        Map<String, Object> postgresql = new LinkedHashMap<>();
        postgresql.put("version", versionOf(adopt, defaultVersion));
        if (adopt.getParameters() != null && !adopt.getParameters().isEmpty()) {
            Map<String, String> parameters = new java.util.TreeMap<>();
            adopt.getParameters().forEach((k, v) -> parameters.put(k, v.trim()));
            postgresql.put("parameters", parameters);
        }
        spec.put("postgresql", postgresql);
        Map<String, Object> volume = new LinkedHashMap<>();
        volume.put("size", storageSize);
        volume.put("storageClass", storageClass);
        spec.put("volume", volume);
        String memory = memoryMi + "Mi";
        spec.put("resources", Map.of(
                "requests", Map.of("cpu", cpu, "memory", memory),
                "limits", Map.of("cpu", cpu, "memory", memory)));
        spec.put("standby", Map.of("s3_wal_path", adopt.getS3WalPath()));
        spec.put("enableConnectionPooler", false);
        List<Map<String, Object>> env = standbyEnv(name, adopt);
        env.addAll(backupEnv(adopt.getBackupSecret()));
        spec.put("env", env);
        Map<String, Object> cr = new LinkedHashMap<>();
        cr.put("apiVersion", "acid.zalan.do/v1");
        cr.put("kind", "postgresql");
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("name", name);
        metadata.put("namespace", namespace);
        metadata.put("labels", labels);
        cr.put("metadata", metadata);
        cr.put("spec", spec);
        return cr;
    }

    private static List<Map<String, Object>> standbyEnv(String name, AdoptOptions adopt) {
        List<Map<String, Object>> env = new ArrayList<>();
        env.add(secretEnv("STANDBY_AWS_ACCESS_KEY_ID", s3SecretName(name), "AWS_ACCESS_KEY_ID"));
        env.add(secretEnv("STANDBY_AWS_SECRET_ACCESS_KEY", s3SecretName(name), "AWS_SECRET_ACCESS_KEY"));
        env.add(Map.of("name", "STANDBY_USE_WALG_RESTORE", "value", "true"));
        if (adopt.getS3Endpoint() != null && !adopt.getS3Endpoint().isBlank()) {
            env.add(Map.of("name", "STANDBY_AWS_ENDPOINT", "value", adopt.getS3Endpoint().trim()));
            env.add(Map.of("name", "STANDBY_AWS_S3_FORCE_PATH_STYLE", "value", "true"));
        }
        if (adopt.getS3Region() != null && !adopt.getS3Region().isBlank()) {
            env.add(Map.of("name", "STANDBY_AWS_REGION", "value", adopt.getS3Region().trim()));
        }
        return env;
    }

    /**
     * L'identité S3 PROPRE au cluster, pour l'archivage de ses WAL et ses sauvegardes : sans elle, la configuration de
     * l'opérateur ne donne qu'un bucket sans clés et {@code wal-push} échoue (ADR 0119, mesuré le 2026-12-11). Vide si
     * aucun Secret n'est désigné.
     */
    static List<Map<String, Object>> backupEnv(String backupSecret) {
        List<Map<String, Object>> env = new ArrayList<>();
        if (backupSecret != null && !backupSecret.isBlank()) {
            for (String key : BACKUP_KEYS) {
                env.add(secretEnv(key, backupSecret.trim(), key));
            }
        }
        return env;
    }

    /** Le Secret de sauvegarde ne peut être que {@code <cluster>-walg-<env>} : jamais celui d'un autre cluster du namespace. */
    static String backupSecretRefusal(String name, String backupSecret) {
        if (backupSecret == null || backupSecret.isBlank()) {
            return null;
        }
        String prefix = name + "-walg-";
        String s = backupSecret.trim();
        if (!s.startsWith(prefix) || !BACKUP_ENV.matcher(s.substring(prefix.length())).matches()) {
            return "adopt.backup_secret must be " + prefix + "<env> (a Secret of the cluster's namespace)";
        }
        return null;
    }

    /**
     * Pose (ou retire, {@code backupSecret} vide) l'identité S3 de sauvegarde dans le CR. Le Secret doit EXISTER : un
     * {@code secretKeyRef} absent laisserait les pods redémarrés en {@code CreateContainerConfigError}. L'opérateur
     * redémarre les pods (bascule Patroni) pour appliquer l'environnement.
     */
    static void setBackup(KubernetesClient client, String namespace, String name, String backupSecret) {
        String refused = backupSecretRefusal(name, backupSecret);
        if (refused != null) {
            throw new IllegalArgumentException(refused);
        }
        if (backupSecret != null && !backupSecret.isBlank()) {
            Secret s = client.secrets().inNamespace(namespace).withName(backupSecret.trim()).get();
            if (s == null || s.getData() == null || !s.getData().keySet().containsAll(BACKUP_KEYS)) {
                throw new IllegalStateException("adopt.backup_secret: Secret " + backupSecret.trim() + " absent from " + namespace
                        + " or without " + BACKUP_KEYS);
            }
        }
        edit(client, namespace, name, cr -> {
            Map<String, Object> spec = specOf(cr);
            List<Object> kept = new ArrayList<>();
            if (spec.get("env") instanceof List<?> env) {
                for (Object e : env) {
                    if (!(e instanceof Map<?, ?> m && BACKUP_KEYS.contains(String.valueOf(m.get("name"))))) {
                        kept.add(e);
                    }
                }
            }
            kept.addAll(backupEnv(backupSecret));
            spec.put("env", kept);
            cr.getAdditionalProperties().put("spec", spec);
        });
    }

    private static Map<String, Object> secretEnv(String envName, String secret, String key) {
        return Map.of("name", envName, "valueFrom", Map.of("secretKeyRef", Map.of("name", secret, "key", key)));
    }

    private static Secret secret(String secretName, String namespace, Map<String, String> labels, Map<String, String> values) {
        Map<String, String> data = new LinkedHashMap<>();
        values.forEach((k, v) -> data.put(k, Base64.getEncoder().encodeToString(v.getBytes(StandardCharsets.UTF_8))));
        return new SecretBuilder().withNewMetadata().withName(secretName).withNamespace(namespace).withLabels(labels).endMetadata()
                .withType("Opaque").withData(data).build();
    }

    /** Les Secrets que le cluster lit : les clés S3 et les mots de passe de la source ({@code postgres}, {@code standby}). */
    static List<Secret> secrets(String name, String namespace, Map<String, String> labels, Map<String, String> credentials) {
        return List.of(
                secret(s3SecretName(name), namespace, labels, Map.of(
                        "AWS_ACCESS_KEY_ID", credentials.get(S3_ACCESS_KEY), "AWS_SECRET_ACCESS_KEY", credentials.get(S3_SECRET_KEY))),
                secret(roleSecretName("postgres", name), namespace, labels,
                        Map.of("username", "postgres", "password", credentials.get(POSTGRES_PASSWORD))),
                secret(roleSecretName("standby", name), namespace, labels,
                        Map.of("username", "standby", "password", credentials.get(STANDBY_PASSWORD))));
    }

    /**
     * L'entrée du cluster, sur le seul port de la base (5432) : les pods de graal-api, les runs du locataire, les pods du
     * locataire qui portent l'étiquette d'adhésion de CET entrepôt ; et sur 5432 et 8008 les pods du cluster entre eux et
     * l'opérateur. Plus, sur 5432 seulement, TOUS les pods de chaque namespace de {@code clientNamespaces} (jamais 8008). AUCUNE règle de sortie n'est posée : un standby joint S3, le DNS et l'API Kubernetes (Patroni).
     */
    static NetworkPolicy networkPolicy(String name, String namespace, Map<String, String> labels, Tenant tenant, String platformNamespace,
                                       Map<String, String> platformApiLabels, String runNamespace, String operatorNamespace) {
        return networkPolicy(name, namespace, labels, tenant, platformNamespace, platformApiLabels, runNamespace, operatorNamespace, List.of());
    }

    static NetworkPolicy networkPolicy(String name, String namespace, Map<String, String> labels, Tenant tenant, String platformNamespace,
                                       Map<String, String> platformApiLabels, String runNamespace, String operatorNamespace,
                                       List<String> clientNamespaces) {
        List<NetworkPolicyPeer> clients = new ArrayList<>();
        if (platformNamespace != null && !platformNamespace.isBlank() && platformApiLabels != null && !platformApiLabels.isEmpty()) {
            clients.add(new NetworkPolicyPeerBuilder()
                    .withNewNamespaceSelector().withMatchLabels(Map.of("kubernetes.io/metadata.name", platformNamespace)).endNamespaceSelector()
                    .withNewPodSelector().withMatchLabels(platformApiLabels).endPodSelector().build());
        }
        if (runNamespace != null && !runNamespace.isBlank() && !runNamespace.equals(namespace)) {
            clients.add(new NetworkPolicyPeerBuilder()
                    .withNewNamespaceSelector().withMatchLabels(Map.of("kubernetes.io/metadata.name", runNamespace)).endNamespaceSelector()
                    .withNewPodSelector().withMatchLabels(Map.of("tenant_id", tenant.getId())).endPodSelector().build());
        }
        clients.add(new NetworkPolicyPeerBuilder().withNewPodSelector().withMatchLabels(Map.of(
                "tenant_id", tenant.getId(), KubernetesManagedDatabaseSchedulerAdapter.CLIENT_LABEL, name)).endPodSelector().build());
        for (String clientNamespace : clientNamespaces == null ? List.<String>of() : clientNamespaces) {
            clients.add(new NetworkPolicyPeerBuilder()
                    .withNewNamespaceSelector().withMatchLabels(Map.of("kubernetes.io/metadata.name", clientNamespace)).endNamespaceSelector().build());
        }
        NetworkPolicyIngressRule clientRule = new NetworkPolicyIngressRuleBuilder().withFrom(clients)
                .addNewPort().withProtocol("TCP").withNewPort(5432).endPort().build();
        List<NetworkPolicyPeer> members = new ArrayList<>();
        members.add(new NetworkPolicyPeerBuilder().withNewPodSelector().withMatchLabels(Map.of("cluster-name", name)).endPodSelector().build());
        if (operatorNamespace != null && !operatorNamespace.isBlank()) {
            members.add(new NetworkPolicyPeerBuilder()
                    .withNewNamespaceSelector().withMatchLabels(Map.of("kubernetes.io/metadata.name", operatorNamespace)).endNamespaceSelector().build());
        }
        NetworkPolicyIngressRule memberRule = new NetworkPolicyIngressRuleBuilder().withFrom(members)
                .addNewPort().withProtocol("TCP").withNewPort(5432).endPort()
                .addNewPort().withProtocol("TCP").withNewPort(8008).endPort().build();
        return new NetworkPolicyBuilder().withNewMetadata().withName(name).withNamespace(namespace).withLabels(labels).endMetadata()
                .withNewSpec().withNewPodSelector().withMatchLabels(Map.of("cluster-name", name)).endPodSelector()
                .withPolicyTypes("Ingress").withIngress(clientRule, memberRule).endSpec().build();
    }

    // --- Kubernetes -------------------------------------------------------------------------------

    static GenericKubernetesResource find(KubernetesClient client, String namespace, String name) {
        return client.genericKubernetesResources(CONTEXT).inNamespace(namespace).withName(name).get();
    }

    /**
     * Réécrit la politique réseau d'un cluster déjà adopté : le cluster, lui, n'est pas touché. Suppression puis création,
     * et non `update` : le Role de graal n'accorde que get/list/watch/create/delete sur les NetworkPolicy
     * (`deploy/install/graal-run-rbac.yaml`, et le Role du paved road) — mesuré sur dev le 2026-12-10, un `update` rendait
     * 403. Entre les deux appels, le namespace reste sous sa politique par défaut (default-deny) : la fenêtre FERME, elle
     * n'ouvre rien.
     */
    static void replaceNetworkPolicy(KubernetesClient client, String namespace, NetworkPolicy policy) {
        var policies = client.network().v1().networkPolicies().inNamespace(namespace);
        policies.withName(policy.getMetadata().getName()).delete();
        policies.withName(policy.getMetadata().getName()).waitUntilCondition(java.util.Objects::isNull, 30, java.util.concurrent.TimeUnit.SECONDS);
        policies.resource(policy).create();
    }

    /** Secrets d'abord (le pod les lit), puis le CR, puis la politique réseau ; un échec retire ce qui a été créé. */
    static void create(KubernetesClient client, String namespace, String name, Map<String, Object> cr, List<Secret> secrets, NetworkPolicy policy) {
        try {
            client.network().v1().networkPolicies().inNamespace(namespace).resource(policy).create();
            for (Secret s : secrets) {
                client.secrets().inNamespace(namespace).resource(s).create();
            }
            client.genericKubernetesResources(CONTEXT).inNamespace(namespace)
                    .resource(Serialization.unmarshal(Serialization.asJson(cr), GenericKubernetesResource.class)).create();
        } catch (RuntimeException e) {
            try {
                remove(client, namespace, name, true);
            } catch (RuntimeException cleanup) {
                // le ménage est un filet : l'erreur d'origine est la seule rendue
            }
            throw e;
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> specOf(GenericKubernetesResource cr) {
        Object spec = cr.getAdditionalProperties().get("spec");
        return spec instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    static boolean isStandby(GenericKubernetesResource cr) {
        return cr != null && specOf(cr).get("standby") != null;
    }

    /** Le nombre d'instances voulu : 0 arrêté, 1 pendant le standby, 2 une fois promu. */
    static void scale(KubernetesClient client, String namespace, String name, boolean running) {
        edit(client, namespace, name, cr -> {
            Map<String, Object> spec = specOf(cr);
            spec.put("numberOfInstances", running ? (spec.get("standby") != null ? STANDBY_INSTANCES : PRIMARY_INSTANCES) : 0);
            cr.getAdditionalProperties().put("spec", spec);
        });
    }

    /** Retirer {@code spec.standby} (et l'environnement {@code STANDBY_*}) : l'opérateur promeut. Irréversible. */
    static void promote(KubernetesClient client, String namespace, String name) {
        edit(client, namespace, name, cr -> {
            Map<String, Object> spec = specOf(cr);
            spec.remove("standby");
            if (spec.get("env") instanceof List<?> env) {
                List<Object> kept = new ArrayList<>();
                for (Object e : env) {
                    if (!(e instanceof Map<?, ?> m && String.valueOf(m.get("name")).startsWith("STANDBY_"))) {
                        kept.add(e);
                    }
                }
                spec.put("env", kept);
            }
            if (spec.get("numberOfInstances") instanceof Number n && n.intValue() > 0) {
                spec.put("numberOfInstances", PRIMARY_INSTANCES);
            }
            cr.getAdditionalProperties().put("spec", spec);
        });
    }

    /**
     * Monte la majeure d'un cluster PROMU : {@code spec.postgresql.version} et, si l'exploitant en donne une,
     * {@code spec.dockerImage} (l'image Spilo de la cible). C'est l'OPÉRATEUR qui fait le {@code pg_upgrade} (son mode de
     * montée de majeure doit être {@code manual} ou {@code full}). Refus 409 nommé : encore en standby (sa majeure est celle de
     * la source), arrêté (0 instance), déjà à la cible ou au-delà.
     */
    static void upgrade(KubernetesClient client, String namespace, String name, String targetVersion, String dockerImage) {
        GenericKubernetesResource cr = find(client, namespace, name);
        if (cr == null) {
            throw graal.systems.system.StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(name);
        }
        Map<String, Object> spec = specOf(cr);
        if (spec.get("standby") != null) {
            throw graal.systems.system.StandardErrorCodes.DATAWAREHOUSE_UPGRADE_REFUSED.conflict(name,
                    "the cluster is still a standby of its source (its major is the source's): promote it first");
        }
        if (!(spec.get("numberOfInstances") instanceof Number n) || n.intValue() < 1) {
            throw graal.systems.system.StandardErrorCodes.DATAWAREHOUSE_UPGRADE_REFUSED.conflict(name,
                    "the cluster is stopped: start it first, the operator upgrades running pods");
        }
        Object postgresql = spec.get("postgresql");
        String current = postgresql instanceof Map<?, ?> m && m.get("version") != null ? String.valueOf(m.get("version")) : null;
        if (current != null && majorOf(current) >= majorOf(targetVersion)) {
            throw graal.systems.system.StandardErrorCodes.DATAWAREHOUSE_UPGRADE_REFUSED.conflict(name,
                    "already at major " + current + " (target " + targetVersion + ")");
        }
        edit(client, namespace, name, latest -> {
            Map<String, Object> latestSpec = specOf(latest);
            Map<String, Object> pg = latestSpec.get("postgresql") instanceof Map<?, ?> m ? new LinkedHashMap<>((Map<String, Object>) m) : new LinkedHashMap<>();
            pg.put("version", targetVersion);
            latestSpec.put("postgresql", pg);
            if (dockerImage != null && !dockerImage.isBlank()) {
                latestSpec.put("dockerImage", dockerImage.trim());
            }
            latest.getAdditionalProperties().put("spec", latestSpec);
        });
    }

    private static int majorOf(String version) {
        try {
            return Integer.parseInt(version.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static void edit(KubernetesClient client, String namespace, String name, Consumer<GenericKubernetesResource> change) {
        for (int attempt = 1; ; attempt++) {
            try {
                client.genericKubernetesResources(CONTEXT).inNamespace(namespace).withName(name).edit(cr -> {
                    change.accept(cr);
                    return cr;
                });
                return;
            } catch (KubernetesClientException e) {
                if (e.getCode() != 409 || attempt >= 5) {
                    throw e;
                }
                try {
                    Thread.sleep(20L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /**
     * Retire le CR (l'opérateur retire StatefulSet et Services), la politique réseau et nos Secrets, PAR NOM (le Role n'a
     * ni {@code deletecollection} ni {@code list} des secrets) ; les volumes seulement si {@code purge}, par le label que
     * l'opérateur pose sur ses PVC ({@code cluster-name}). Ne touche rien d'autre que ce qui porte le nom de CET entrepôt.
     */
    static void remove(KubernetesClient client, String namespace, String name, boolean purge) {
        client.genericKubernetesResources(CONTEXT).inNamespace(namespace).withName(name).delete();
        client.network().v1().networkPolicies().inNamespace(namespace).withName(name).delete();
        for (String secret : List.of(s3SecretName(name), roleSecretName("postgres", name), roleSecretName("standby", name))) {
            client.secrets().inNamespace(namespace).withName(secret).delete();
        }
        if (purge) {
            for (var pvc : client.persistentVolumeClaims().inNamespace(namespace).withLabels(Map.of("cluster-name", name)).list().getItems()) {
                client.persistentVolumeClaims().inNamespace(namespace).withName(pvc.getMetadata().getName()).delete();
            }
        }
    }

    /** {@code running}, {@code starting}, {@code stopped}, {@code failed} ou {@code unknown}, d'après le statut du CR. */
    static String status(GenericKubernetesResource cr) {
        if (cr == null) {
            return "unknown";
        }
        if (specOf(cr).get("numberOfInstances") instanceof Number n && n.intValue() == 0) {
            return "stopped";
        }
        Object status = cr.getAdditionalProperties().get("status");
        String phase = status instanceof Map<?, ?> m && m.get("PostgresClusterStatus") != null ? String.valueOf(m.get("PostgresClusterStatus")) : "";
        return switch (phase) {
            case "Running" -> "running";
            case "CreateFailed", "SyncFailed", "UpdateFailed", "Invalid" -> "failed";
            default -> "starting";
        };
    }
}

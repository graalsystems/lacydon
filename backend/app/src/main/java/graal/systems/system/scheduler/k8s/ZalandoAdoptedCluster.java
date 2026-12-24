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
 * A Zalando ({@code postgresql.acid.zalan.do}) cluster ADOPTED (ADR 0119): a STANDBY copy of a tenant's cluster,
 * created by graal-api in the infrastructure's namespace, which replays the source's WAL-G archive through
 * {@code spec.standby.s3_wal_path}. Never access to the source: neither network to its pods, nor an object of
 * its namespace.
 *
 * <p>Pure on the Kubernetes side: each method receives a client and a namespace, the caller (the adapter) does
 * the {@code subscribeOn} and the infrastructure's admission rule. The cluster name is that of the warehouse
 * ({@code dw-<sig40>}): the operator requires the {@code <teamId>-} prefix, and its master Service bears that
 * same name, so the warehouse host does not change.</p>
 */
final class ZalandoAdoptedCluster {

    static final String TEAM_ID = "dw";
    static final ResourceDefinitionContext CONTEXT = new ResourceDefinitionContext.Builder()
            .withGroup("acid.zalan.do").withVersion("v1").withKind("postgresql").withPlural("postgresqls").withNamespaced(true).build();

    /** The keys of the tenant's secret (JSON), read by the manager. */
    static final String S3_ACCESS_KEY = "s3_access_key";
    static final String S3_SECRET_KEY = "s3_secret_key";
    static final String POSTGRES_PASSWORD = "postgres_password";
    static final String STANDBY_PASSWORD = "standby_password";

    /** Major version of an adopted cluster with neither {@code source_version} nor one in {@code s3_wal_path} (ADR 0119). */
    static final String DEFAULT_VERSION = "18";
    /** Spilo stores the archive of a major version under {@code .../wal/<major>}. */
    static final Pattern WAL_PATH_VERSION = Pattern.compile("/wal/([0-9]{1,2})/?$");
    static final int STANDBY_INSTANCES = 1;
    static final int PRIMARY_INSTANCES = 2;

    static final Pattern S3_WAL_PATH = Pattern.compile("^s3://[a-z0-9][a-z0-9.-]{1,61}[a-z0-9](/[A-Za-z0-9._/=-]{0,500})?$");
    static final Pattern VERSION = Pattern.compile("^(1[0-9]|[0-9])$");
    static final Pattern REGION = Pattern.compile("^[a-z0-9-]{1,32}$");
    /**
     * The settings a hot standby must have at least equal to those of the source (otherwise PostgreSQL refuses to
     * replay, or Patroni asks for a restart at every sync). Closed list: nothing else goes from the request to the
     * CR.
     */
    static final java.util.Set<String> PARAMETERS = java.util.Set.of("max_connections", "max_worker_processes", "max_wal_senders",
            "max_prepared_transactions", "max_locks_per_transaction");
    static final Pattern PARAMETER_VALUE = Pattern.compile("^[0-9]{1,6}$");

    /** At most this many client namespaces (ADR 0119, 2026-12-10). */
    static final int MAX_CLIENT_NAMESPACES = 5;
    static final Pattern NAMESPACE = Pattern.compile("^[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?$");
    /** Environment suffix of the backup Secret ({@code <cluster>-walg-<env>}, role {@code postgres-walg-bucket}). */
    static final Pattern BACKUP_ENV = Pattern.compile("^[a-z0-9]{1,16}$");
    /** The keys the backup Secret carries, and the Spilo variables they become (same names). */
    static final List<String> BACKUP_KEYS = List.of("WAL_S3_BUCKET", "AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY");
    /** Never opened to the database, without exception: the system namespaces (and {@code kube-*}). */
    static final java.util.Set<String> FORBIDDEN_CLIENT_NAMESPACES = java.util.Set.of("kube-system", "kube-public", "kube-node-lease", "default");

    private ZalandoAdoptedCluster() {
    }

    /** The secret of the archive's S3 keys (read through {@code secretKeyRef} in the pod). */
    static String s3SecretName(String clusterName) {
        return clusterName + "-s3";
    }

    /** Secrets the operator reuses if present: {@code <role>.<cluster>.credentials.postgresql.acid.zalan.do}. */
    static String roleSecretName(String role, String clusterName) {
        return role + "." + clusterName + ".credentials.postgresql.acid.zalan.do";
    }

    /** Refuses a malformed option BEFORE any secret and any object; {@code null} = valid. */
    static String refusal(AdoptOptions adopt) {
        return refusal(adopt, null, null);
    }

    /**
     * {@link #refusal(AdoptOptions)} and, for {@code client_namespaces}, the platform namespace and that of the
     * tenant's runs (never opened: they have their own rules). Null = not checked.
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

    /** Client namespaces: at most 5, DNS-1123 label, no duplicates, never a system, platform or runs namespace. */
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

    /** The major version in Spilo's archive path ({@code .../wal/17}), {@code null} if the path carries none. */
    static String walPathVersion(String s3WalPath) {
        if (s3WalPath == null) {
            return null;
        }
        java.util.regex.Matcher m = WAL_PATH_VERSION.matcher(s3WalPath.trim());
        return m.find() ? m.group(1) : null;
    }

    /**
     * The cluster's major version. A standby replays the source's archive: its major version MUST be the source's.
     * In
     * order: {@code adopt.source_version} if given; otherwise the one {@code adopt.s3_wal_path} carries
     * ({@code .../wal/17}); otherwise {@code defaultVersion} (operator setting,
     * {@code graal.datawarehouse.managed.zalando.default-version}), which therefore only applies to an archive
     * without a readable major version.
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

    /** The CR: a standby of the archive, never a {@code clone} or access to the source. No secret value. */
    static Map<String, Object> clusterSpec(String name, String namespace, Map<String, String> labels, AdoptOptions adopt, String cpu,
                                           long memoryMi, String storageSize, String storageClass) {
        return clusterSpec(name, namespace, labels, adopt, cpu, memoryMi, storageSize, storageClass, null);
    }

    /**
     * {@code dockerImage}: the cluster's Spilo image (that of the source, from the operator's registry). Empty:
     * the operator's one, refused by an admission that only allows the platform's registry (measured on dev on
     * 2026-11-15: {@code tenant-guardrails} refuses {@code ghcr.io/zalando/spilo-17}, CR in CreateFailed).
     */
    static Map<String, Object> clusterSpec(String name, String namespace, Map<String, String> labels, AdoptOptions adopt, String cpu,
                                           long memoryMi, String storageSize, String storageClass, String dockerImage) {
        return clusterSpec(name, namespace, labels, adopt, cpu, memoryMi, storageSize, storageClass, dockerImage, DEFAULT_VERSION);
    }

    /** {@code defaultVersion}: used without {@code adopt.source_version} (see {@link #versionOf(AdoptOptions, String)}). */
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
     * The S3 identity SPECIFIC to the cluster, for archiving its WALs and for its backups: without it, the
     * operator's configuration only gives a bucket without keys and {@code wal-push} fails (ADR 0119, measured on
     * 2026-12-11). Empty if no Secret is designated.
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

    /** The backup Secret can only be {@code <cluster>-walg-<env>}: never that of another cluster of the namespace. */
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
     * Sets (or removes, {@code backupSecret} empty) the backup S3 identity in the CR. The Secret must EXIST: a
     * missing {@code secretKeyRef} would leave the restarted pods in {@code CreateContainerConfigError}. The
     * operator restarts the pods (Patroni switchover) to apply the environment.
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

    /** The Secrets the cluster reads: the S3 keys and the source's passwords ({@code postgres}, {@code standby}). */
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
     * The cluster's ingress, on the database port only (5432): the graal-api pods, the tenant's runs, the tenant's
     * pods that carry the membership label of THIS warehouse; and on 5432 and 8008 the cluster's pods among
     * themselves and the operator. Plus, on 5432 only, ALL the pods of each namespace of {@code clientNamespaces}
     * (never 8008). NO egress rule is set: a standby reaches S3, DNS and the Kubernetes API (Patroni).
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
     * Rewrites the network policy of an already adopted cluster: the cluster itself is not touched. Deletion then
     * creation, and not `update`: graal's Role only grants get/list/watch/create/delete on NetworkPolicies
     * (`deploy/install/graal-run-rbac.yaml`, and the paved road Role) — measured on dev on 2026-12-10, an `update`
     * returned
     * 403. Between the two calls, the namespace stays under its default policy (default-deny): the window CLOSES, it
     * opens nothing.
     */
    static void replaceNetworkPolicy(KubernetesClient client, String namespace, NetworkPolicy policy) {
        var policies = client.network().v1().networkPolicies().inNamespace(namespace);
        policies.withName(policy.getMetadata().getName()).delete();
        policies.withName(policy.getMetadata().getName()).waitUntilCondition(java.util.Objects::isNull, 30, java.util.concurrent.TimeUnit.SECONDS);
        policies.resource(policy).create();
    }

    /** Secrets first (the pod reads them), then the CR, then the network policy; a failure removes what was created. */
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
                // the cleanup is a safety net: the original error is the only one returned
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

    /** The desired number of instances: 0 stopped, 1 during standby, 2 once promoted. */
    static void scale(KubernetesClient client, String namespace, String name, boolean running) {
        edit(client, namespace, name, cr -> {
            Map<String, Object> spec = specOf(cr);
            spec.put("numberOfInstances", running ? (spec.get("standby") != null ? STANDBY_INSTANCES : PRIMARY_INSTANCES) : 0);
            cr.getAdditionalProperties().put("spec", spec);
        });
    }

    /** Removing {@code spec.standby} (and the {@code STANDBY_*} environment): the operator promotes. Irreversible. */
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
     * Upgrades the major version of a PROMOTED cluster: {@code spec.postgresql.version} and, if the operator gives
     * one, {@code spec.dockerImage} (the target's Spilo image). It is the OPERATOR that does the {@code pg_upgrade}
     * (its major upgrade mode must be {@code manual} or {@code full}). Explicit 409 refusal: still in standby (its
     * major version is that of the source), stopped (0 instances), already at the target or beyond.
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
     * Removes the CR (the operator removes StatefulSet and Services), the network policy and our Secrets, BY NAME
     * (the Role has neither {@code deletecollection} nor {@code list} on secrets); the volumes only if {@code
     * purge}, through the label that the operator puts on its PVCs ({@code cluster-name}). Touches nothing but what
     * bears the name of THIS warehouse.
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

    /** {@code running}, {@code starting}, {@code stopped}, {@code failed} or {@code unknown}, from the CR status. */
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

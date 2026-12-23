package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import graal.systems.k8s.NamespaceUtils;

import java.util.List;
import java.util.regex.Pattern;

/**
 * ADR 0114, lot K3 (decision 4, amends ADR 0088 §4): a {@code cluster-secret} Kerberos identity designates a
 * {@code Secret} of the namespace of an infrastructure of the tenant — a keytab ({@code keytab} content) or
 * Hadoop
 * delegation tokens obtained by the customer ({@code hdfs fetchdt}, {@code delegation-token} content). graal
 * NEVER READS
 * this Secret: neither the vault nor the Kubernetes API; it is the node's kubelet that mounts it into the
 * run's pod (node
 * authorizer), in a PLATFORM container only ({@code kinit}, or {@code hadoop-tokens} for the tokens).
 *
 * <p>The PURE rules, shared by the identity manager (on write) and the scheduler (at launch):</p>
 * <ul>
 *   <li>the shape of the name (DNS-1123, 253 characters) and of the key (that of a Secret key);</li>
 *   <li>the names that graal CREATES in a namespace (run Secret, pull secret, warehouse, managed KDC, store,
 *       adopted cluster): refused — otherwise an identity would get a platform Secret mounted into a run, and
 *       tokens
 *       would end up readable by the user's code;</li>
 *   <li>the PLACE ({@link #placementProblem}): the place rule of a managed workload ({@code
 *   RelayedWorkloads#managedRefusal}),
 *       WITHOUT the "trusted" requirement — a Kubernetes infrastructure PRIVATE to the tenant, its OWN
 *       namespace, never
 *       that of the platform runs ({@code graal.run.namespace}), nor that of the platform or a {@code
 *       kube-*}, nor that
 *       of ANOTHER infrastructure of the SAME cluster (whatever its tenant; cluster compared by fingerprint
 *       of the
 *       apiserver URL, {@link #clusterFingerprint}, since the security review of #954): a designated Secret
 *       can only be
 *       mounted by the runs of this single infrastructure. The run of a {@code cluster-secret} identity goes
 *       to it
 *       alone.</li>
 * </ul>
 */
public final class KerberosClusterSecrets {

    /** A Kubernetes object name (DNS-1123 subdomain), 253 characters at most. */
    public static final Pattern SECRET_NAME = Pattern.compile("^[a-z0-9]([-a-z0-9]*[a-z0-9])?(\\.[a-z0-9]([-a-z0-9]*[a-z0-9])?)*$");
    /** A Secret key ({@code [-._a-zA-Z0-9]+}), 253 characters at most, never {@code .} or {@code ..}. */
    public static final Pattern SECRET_KEY = Pattern.compile("^[-._a-zA-Z0-9]{1,253}$");
    static final int MAX_NAME = 253;

    /** What graal slips into the names it creates: the fingerprint of an identifier (sig40), a UUID. */
    private static final Pattern SIG40 = Pattern.compile("[0-9a-f]{40}");
    private static final Pattern UUID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    /** Suffixes of the Secrets graal creates ({@code <run>-run-credentials}, {@code <run>-pull}, adopted cluster…). */
    private static final List<String> RESERVED_SUFFIXES = List.of("-run-credentials", "-pull", "-s3", ".credentials.postgresql.acid.zalan.do");

    private KerberosClusterSecrets() {
    }

    /** Null if {@code name} can designate the Secret of an identity; otherwise why not (fixed text, in English). */
    public static String nameProblem(String name) {
        if (name == null || name.isBlank()) {
            return "secret_name is required for source cluster-secret: the name of a Secret of the namespace of the infrastructure";
        }
        if (name.length() > MAX_NAME || !SECRET_NAME.matcher(name).matches()) {
            return "secret_name must be the name of a Kubernetes Secret (lower case DNS-1123 subdomain, 253 characters at most)";
        }
        if (SIG40.matcher(name).find() || UUID.matcher(name).find() || RESERVED_SUFFIXES.stream().anyMatch(name::endsWith)) {
            return "secret_name names a Secret that graal creates (run, pull, managed warehouse, KDC or store): "
                    + "a Kerberos identity designates a Secret of the client only";
        }
        return null;
    }

    /** Null if {@code key} can designate the key of a Secret; otherwise why not. */
    public static String keyProblem(String key) {
        if (key == null || key.isBlank()) {
            return "secret_key is required for source cluster-secret: the key of the Secret that holds the keytab or the tokens";
        }
        if (!SECRET_KEY.matcher(key).matches() || ".".equals(key) || "..".equals(key)) {
            return "secret_key must be the key of a Kubernetes Secret ([-._a-zA-Z0-9], 253 characters at most)";
        }
        return null;
    }

    /**
     * Security review of #954, minor 2: the OTHER infrastructures that name the same namespace ON THE SAME CLUSTER
     * (fingerprint {@link #clusterFingerprint}), counted separately by their tenant. A row without a fingerprint
     * (written
     * before the column and never rewritten since) counts as being of the same cluster: a false positive is an
     * explicit
     * refusal, never a leak.
     */
    public record NamespaceSharing(long sameTenant, long otherTenants) {
        public static final NamespaceSharing NONE = new NamespaceSharing(0, 0);

        public boolean shared() {
            return this.sameTenant > 0 || this.otherTenants > 0;
        }
    }

    /** Fingerprint prefix of a cluster reached through the ServiceAccount of the graal-api pod (no kubeconfig). */
    public static final String IN_CLUSTER = "in-cluster";

    /**
     * Security review of #954, minor 2: the clear FINGERPRINT of a target's cluster — {@value #IN_CLUSTER} for
     * the graal-api
     * cluster, {@code sha256:<hex>} of the apiserver URL of the kubeconfig's current context (case-insensitive,
     * without a
     * trailing "/"), otherwise {@code null} (unreadable target, other mode). Set in
     * {@code s_system.infrastructure.cluster_fingerprint} on EVERY write of the infrastructure. The URL itself is
     * never
     * stored in clear.
     */
    public static String clusterFingerprint(graal.systems.core.Target target) {
        if (!(target instanceof KubernetesTarget k)) {
            return null;
        }
        String mode = k.getMode() == null ? "" : k.getMode().trim();
        if (IN_CLUSTER.equalsIgnoreCase(mode) || "frompod".equalsIgnoreCase(mode)) {
            return IN_CLUSTER;
        }
        if (!"kubeconfig".equalsIgnoreCase(mode) || k.getKubeconfig() == null || k.getKubeconfig().isBlank()) {
            return null;
        }
        String content;
        try {
            content = graal.systems.core.KubeconfigPolicy.content(k.getKubeconfig());
        } catch (RuntimeException e) {
            return null;
        }
        return graal.systems.core.KubeconfigPolicy.currentServer(content, k.getContext())
                .map(server -> {
                    String normalized = server.trim().toLowerCase(java.util.Locale.ROOT);
                    while (normalized.endsWith("/")) {
                        normalized = normalized.substring(0, normalized.length() - 1);
                    }
                    try {
                        byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                                .digest(normalized.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        return "sha256:" + java.util.HexFormat.of().formatHex(digest);
                    } catch (java.security.NoSuchAlgorithmException e) {
                        throw new IllegalStateException(e);
                    }
                })
                .orElse(null);
    }

    /** True if two fingerprints can designate the same cluster: equal, or one unknown (caution). */
    public static boolean sameCluster(String a, String b) {
        return a == null || b == null || a.equals(b);
    }

    /**
     * Null if a Secret of the namespace of {@code infrastructure} can carry a {@code cluster-secret} identity;
     * otherwise
     * why not. {@code sharing}: the OTHER infrastructures that name the same namespace on the same cluster. When
     * one of them belongs to ANOTHER tenant, the refusal says neither how many nor whose (security review of
     * #954, minor 2:
     * the count served as an oracle).
     */
    public static String placementProblem(Tenant tenant, Infrastructure infrastructure, NamespaceUtils namespaces, NamespaceSharing sharing) {
        if (infrastructure == null) {
            return "infrastructure_id is not an infrastructure of the tenant";
        }
        if (!(infrastructure.getTarget() instanceof KubernetesTarget target)) {
            return "infrastructure " + infrastructure.getId() + " is not a Kubernetes cluster";
        }
        if (!"private".equals(infrastructure.getType())) {
            return "infrastructure " + infrastructure.getId() + " is shared between tenants: the Secret of a Kerberos identity lives in a "
                    + "namespace of an infrastructure PRIVATE to the tenant";
        }
        String own = NamespaceUtils.targetNamespace(target);
        if (own == null) {
            return "infrastructure " + infrastructure.getId() + " has no namespace of its own: the Secret of a Kerberos identity never "
                    + "lives in the run namespace of the platform";
        }
        if (namespaces != null && (own.equals(namespaces.getRunNamespace(tenant)) || namespaces.isRunNamespace(own))) {
            return "namespace " + own + " of infrastructure " + infrastructure.getId() + " is the run namespace of the platform";
        }
        if (namespaces != null && namespaces.isPlatformOrSystemNamespace(own)) {
            return "namespace " + own + " of infrastructure " + infrastructure.getId() + " is the platform's or a system namespace";
        }
        if (sharing != null && sharing.otherTenants() > 0) {
            return "namespace " + own + " of infrastructure " + infrastructure.getId() + " is not exclusive to it on its cluster: "
                    + "its Secrets would be mounted by other runs too";
        }
        if (sharing != null && sharing.sameTenant() > 0) {
            return "namespace " + own + " of infrastructure " + infrastructure.getId() + " is also the namespace of " + sharing.sameTenant()
                    + " other infrastructure(s) of the tenant on the same cluster: its Secrets would be mounted by their runs too";
        }
        return null;
    }

    /** The infrastructure's own namespace, or {@code null}. */
    public static String namespaceOf(Infrastructure infrastructure) {
        return infrastructure != null && infrastructure.getTarget() instanceof KubernetesTarget target ? NamespaceUtils.targetNamespace(target) : null;
    }
}

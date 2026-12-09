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
 * ADR 0114, lot K3 (décision 4, amende l'ADR 0088 §4) : une identité Kerberos {@code cluster-secret} désigne un
 * {@code Secret} du namespace d'une infrastructure du locataire — une keytab (contenu {@code keytab}) ou des jetons de
 * délégation Hadoop obtenus par le client ({@code hdfs fetchdt}, contenu {@code delegation-token}). graal ne LIT JAMAIS
 * ce Secret : ni le coffre, ni l'API Kubernetes ; c'est le kubelet du nœud qui le monte dans le pod du run (autorisateur
 * de nœud), dans un conteneur de la PLATEFORME seulement ({@code kinit}, ou {@code hadoop-tokens} pour les jetons).
 *
 * <p>Les règles PURES, partagées par le gestionnaire des identités (à l'écriture) et l'ordonnanceur (au lancement) :</p>
 * <ul>
 *   <li>la forme du nom (DNS-1123, 253 caractères) et de la clé (celle d'une clé de Secret) ;</li>
 *   <li>les noms que graal CRÉE dans un namespace (Secret d'un run, secret de pull, entrepôt, KDC géré, magasin,
 *       cluster adopté) : refusés — sinon une identité ferait monter un Secret de la plateforme dans un run, et des jetons
 *       finiraient lisibles par le code de l'utilisateur ;</li>
 *   <li>le LIEU ({@link #placementProblem}) : la règle de lieu d'une charge gérée ({@code RelayedWorkloads#managedRefusal}),
 *       SANS l'exigence « fiable » — infrastructure Kubernetes PRIVÉE au locataire, namespace PROPRE, jamais celui des
 *       runs de la plateforme ({@code graal.run.namespace}), ni celui de la plateforme ou un {@code kube-*}, ni celui
 *       d'une AUTRE infrastructure du MÊME cluster (quel que soit son locataire ; cluster comparé par empreinte de l'URL
 *       de l'apiserver, {@link #clusterFingerprint}, depuis la revue sécurité de #954) : un Secret désigné n'est montable
 *       que par les runs de cette seule infrastructure. Le run d'une identité {@code cluster-secret} part sur elle seule.</li>
 * </ul>
 */
public final class KerberosClusterSecrets {

    /** Un nom d'objet Kubernetes (sous-domaine DNS-1123), 253 caractères au plus. */
    public static final Pattern SECRET_NAME = Pattern.compile("^[a-z0-9]([-a-z0-9]*[a-z0-9])?(\\.[a-z0-9]([-a-z0-9]*[a-z0-9])?)*$");
    /** Une clé de Secret ({@code [-._a-zA-Z0-9]+}), 253 caractères au plus, jamais {@code .} ni {@code ..}. */
    public static final Pattern SECRET_KEY = Pattern.compile("^[-._a-zA-Z0-9]{1,253}$");
    static final int MAX_NAME = 253;

    /** Ce que graal glisse dans les noms qu'il crée : l'empreinte d'un identifiant (sig40), un UUID. */
    private static final Pattern SIG40 = Pattern.compile("[0-9a-f]{40}");
    private static final Pattern UUID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    /** Les suffixes des Secrets que graal crée ({@code <run>-run-credentials}, {@code <run>-pull}, cluster adopté…). */
    private static final List<String> RESERVED_SUFFIXES = List.of("-run-credentials", "-pull", "-s3", ".credentials.postgresql.acid.zalan.do");

    private KerberosClusterSecrets() {
    }

    /** Null si {@code name} peut désigner le Secret d'une identité ; sinon pourquoi pas (texte fixe, en anglais). */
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

    /** Null si {@code key} peut désigner la clé d'un Secret ; sinon pourquoi pas. */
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
     * Revue sécurité de #954, mineur 2 : les AUTRES infrastructures qui nomment le même namespace SUR LE MÊME CLUSTER
     * (empreinte {@link #clusterFingerprint}), comptées à part selon leur locataire. Une ligne sans empreinte (écrite avant
     * la colonne et jamais réécrite depuis) compte comme du même cluster : un faux positif est un refus nommé, jamais une
     * fuite.
     */
    public record NamespaceSharing(long sameTenant, long otherTenants) {
        public static final NamespaceSharing NONE = new NamespaceSharing(0, 0);

        public boolean shared() {
            return this.sameTenant > 0 || this.otherTenants > 0;
        }
    }

    /** Le préfixe de l'empreinte d'un cluster joint par le ServiceAccount du pod de graal-api (aucun kubeconfig). */
    public static final String IN_CLUSTER = "in-cluster";

    /**
     * Revue sécurité de #954, mineur 2 : l'EMPREINTE en clair du cluster d'une cible — {@value #IN_CLUSTER} pour le cluster
     * de graal-api, {@code sha256:<hex>} de l'URL de l'apiserver du contexte courant du kubeconfig (sans casse ni « / » final),
     * sinon {@code null} (cible illisible, autre mode). Posée dans {@code s_system.infrastructure.cluster_fingerprint} à
     * CHAQUE écriture de l'infrastructure. L'URL elle-même n'est jamais stockée en clair.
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

    /** Vrai si deux empreintes peuvent désigner le même cluster : égales, ou l'une inconnue (prudence). */
    public static boolean sameCluster(String a, String b) {
        return a == null || b == null || a.equals(b);
    }

    /**
     * Null si un Secret du namespace de {@code infrastructure} peut porter une identité {@code cluster-secret} ; sinon
     * pourquoi pas. {@code sharing} : les AUTRES infrastructures qui nomment le même namespace sur le même cluster. Quand
     * l'une d'elles est d'un AUTRE locataire, le refus ne dit ni combien ni de qui (revue sécurité de #954, mineur 2 : le
     * compte servait d'oracle).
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

    /** Le namespace propre de l'infrastructure, ou {@code null}. */
    public static String namespaceOf(Infrastructure infrastructure) {
        return infrastructure != null && infrastructure.getTarget() instanceof KubernetesTarget target ? NamespaceUtils.targetNamespace(target) : null;
    }
}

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
import io.fabric8.kubernetes.api.model.DeletionPropagation;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * UNE NetworkPolicy PAR RUN dans {@code graal-run} (ADR 0019 ; revue du 2026-09-28, §2.2.3).
 *
 * <h2>Avant les pods, et possédée par le Job</h2>
 * <p>Deux exigences qui se contredisent en apparence : la policy doit exister AVANT le premier pod
 * du run, et porter une {@code ownerReference} vers le Job, pour que le ramasse-miettes de
 * Kubernetes la supprime avec lui (TTL, kill, suppression). Or l'{@code uid} du Job n'existe
 * qu'après sa création, le Role n'accorde ni {@code update} ni {@code patch} sur les NetworkPolicy
 * (PR infra #756), et ni {@code patch} sur les Jobs (un Job suspendu ne pourrait pas être relancé).
 * D'où quatre gestes, qui n'utilisent que {@code create} et {@code delete} :</p>
 * <ol>
 *   <li>{@code create} de la policy d'AMORCE ({@code <clé>-run-network-boot}), sans propriétaire ;
 *       un refus (403 avant la PR infra, admission…) fait échouer le run AVANT le Job : un run sans
 *       policy ne démarre pas (ADR 0019, conséquences) ;</li>
 *   <li>{@code create} du Job (ou du Deployment, du TFJob…) ;</li>
 *   <li>{@code create} de la MÊME policy sous son nom définitif ({@code <clé>-run-network}), avec
 *       l'{@code ownerReference} vers le Job ;</li>
 *   <li>{@code delete} de l'amorce.</li>
 * </ol>
 * <p>Les NetworkPolicy s'additionnent : entre 2 et 4, deux policies identiques valent une seule.
 * Aucun pod du run n'existe donc sans son isolation. Si le processus meurt entre 1 et 4, l'amorce
 * reste : elle porte les labels du run ({@code run_id}…), que {@code cleanForRun} et le ménage de
 * {@code cleanTarget} balaient.</p>
 *
 * <h2>Ce qu'elle autorise</h2>
 * <p>Le gabarit {@code network-policies-run.yaml.ftl} le dit ligne à ligne. Réglages :
 * {@code graal.run.network-policy.*} ({@code application.yml}). ⚠️ Une NetworkPolicy ne sait
 * qu'AJOUTER des autorisations : tant que la politique de base de l'exploitant ouvre l'intra-namespace de
 * {@code graal-run}, cette policy n'isole rien (ADR 0019, décision 2).</p>
 * <p>DNS (ADR 0083, addendum 2026-11-02) : avec `dns-restricted` (et Cilium), la NetworkPolicy n'ouvre aucun 53 (l'union
 * avec la règle L7 de la CNP en faisait un canal d'exfiltration) ; la CNP, posée pour tout run, porte seule le DNS.</p>
 */
@Slf4j
@Component
public class RunNetworkPolicies {

    /** Le label qui désigne les pods d'un run. Posé par les gabarits, écarté des labels utilisateur. */
    public static final String RUN_LABEL = "graal.systems/run-id";
    /**
     * Clé du modèle : des egress PROPRES à ce run ({@code [{cidr, ports}]}), en plus de ceux de la
     * plateforme — aujourd'hui les destinations des secrets d'un DAG low-code ({@link LowCodeEgress}).
     */
    public static final String EXTRA_EGRESS = "runExtraEgress";
    /**
     * Clé du modèle : des egress PROPRES à ce run vers un namespace du cluster ({@code [{namespace, ports}]}),
     * pour les connexions dont l'hôte est {@code <svc>.<ns>.svc} (lot L1, ADR 0083).
     */
    public static final String EXTRA_NAMESPACES = "runExtraNamespaces";
    /** Clé du modèle : les FQDN exacts (connexions {@code http}) de ce run, ouverts par la CiliumNetworkPolicy. */
    public static final String EXTRA_FQDNS = "runExtraFqdns";
    static final String TEMPLATE = "network-policies-run.yaml.ftl";
    static final String CILIUM_TEMPLATE = "cilium-network-policy-run.yaml.ftl";

    private static final Pattern CIDR = Pattern.compile("^[0-9a-fA-F:.]+/\\d{1,3}$");
    private static final Pattern DNS_LABEL = Pattern.compile("^[a-z0-9]([-a-z0-9]*[a-z0-9])?$");
    /** Un domaine (cluster-domain) : des labels DNS séparés par des points. */
    private static final Pattern DOMAIN = Pattern.compile("^[a-z0-9]([-a-z0-9]*[a-z0-9])?(\\.[a-z0-9]([-a-z0-9]*[a-z0-9])?)*$");
    /** Un motif DNS Cilium : lettres, chiffres, tiret, souligné, point et {@code *}. */
    private static final Pattern DNS_PATTERN = Pattern.compile("^[-a-zA-Z0-9_.*]+$");
    private static final Pattern PORTS = Pattern.compile("^\\d{1,5}(\\+\\d{1,5})*$");

    @Getter
    private final boolean enabled;
    private final String dnsNamespace;
    private final String platformNamespace;
    private final List<Integer> platformPorts;
    private final List<EgressCidr> cidrs;
    private final Map<String, String> platformApiLabels;
    /** Le domaine du cluster (suffixe de {@code <svc>.<ns>.svc.<domaine>}), pour les motifs DNS de la CNP. */
    private final String clusterDomain;
    /** Motifs DNS Cilium en plus (ex. un S3 / RGW adressé par nom) : {@code graal.run.network-policy.dns-extra-patterns}. */
    private final List<String> dnsExtraPatterns;
    /** Vrai : le cluster a Cilium et les connexions {@code http} ouvrent une CiliumNetworkPolicy (501 sinon). */
    @Getter
    @org.springframework.beans.factory.annotation.Value("${graal.run.network-policy.cilium:false}")
    @lombok.Setter
    private boolean cilium;
    /**
     * Vrai : le DNS du run ne vit QUE dans la CiliumNetworkPolicy (NetworkPolicy sans 53, CNP pour tout run, DNS L7 avec
     * motifs du cluster). Exige {@code cilium} et, côté Cilium, {@code tofqdns-dns-reject-response-code: nameError}
     * (ADR 0083, addendum 2026-11-02) : avec {@code refused}, glibc arrête la search-list au premier refus. Faux : inchangé.
     */
    @Getter
    @org.springframework.beans.factory.annotation.Value("${graal.run.network-policy.dns-restricted:false}")
    @lombok.Setter
    private boolean dnsRestricted;

    /** Une sortie par CIDR, sur des ports TCP nommés : jamais « tous les ports ». */
    public record EgressCidr(String cidr, List<Integer> ports) {
    }

    /** Le constructeur d'avant le correctif DNS (domaine {@code cluster.local}, aucun motif en plus). */
    public RunNetworkPolicies(boolean enabled, String dnsNamespace, String platformNamespace, String platformPorts,
                              String egressCidrs, String platformApiLabels) {
        this(enabled, dnsNamespace, platformNamespace, platformPorts, egressCidrs, platformApiLabels, "cluster.local", "");
    }

    @Autowired
    public RunNetworkPolicies(@Value("${graal.run.network-policy.enabled:true}") boolean enabled,
                              @Value("${graal.run.network-policy.dns-namespace:kube-system}") String dnsNamespace,
                              @Value("${graal.run.network-policy.platform-namespace:graal}") String platformNamespace,
                              @Value("${graal.run.network-policy.platform-ports:8080}") String platformPorts,
                              @Value("${graal.run.network-policy.egress-cidrs:}") String egressCidrs,
                              @Value("${graal.run.network-policy.platform-api-labels:app=graal-api}") String platformApiLabels,
                              @Value("${graal.run.network-policy.cluster-domain:cluster.local}") String clusterDomain,
                              @Value("${graal.run.network-policy.dns-extra-patterns:}") String dnsExtraPatterns) {
        this.enabled = enabled;
        this.dnsNamespace = StringUtils.defaultIfBlank(dnsNamespace, "kube-system").trim();
        this.platformNamespace = StringUtils.trimToEmpty(platformNamespace);
        this.platformPorts = parsePorts(StringUtils.defaultString(platformPorts).replace(',', '+'), "platform-ports");
        this.cidrs = parseCidrs(egressCidrs);
        this.platformApiLabels = parseLabels(platformApiLabels);
        this.clusterDomain = StringUtils.defaultIfBlank(clusterDomain, "cluster.local").trim().toLowerCase(java.util.Locale.ROOT);
        if (!DOMAIN.matcher(this.clusterDomain).matches()) {
            throw new IllegalArgumentException("graal.run.network-policy.cluster-domain : « " + this.clusterDomain + " » n'est pas un domaine");
        }
        this.dnsExtraPatterns = parseDnsPatterns(dnsExtraPatterns);
        if (!enabled) {
            log.warn("NetworkPolicy par run COUPÉE (graal.run.network-policy.enabled=false) : les pods des runs de graal-run ne sont PAS isolés les uns des autres");
        }
    }

    /** Les défauts de {@code application.yml} : pour les adaptateurs construits à la main (tests). */
    public static RunNetworkPolicies defaults() {
        return new RunNetworkPolicies(true, "kube-system", "graal", "8080", "", "app=graal-api");
    }

    /** {@code p[,p…]} : des motifs DNS Cilium ({@code matchPattern}), refusés au démarrage s'ils sortent de l'alphabet DNS. */
    static List<String> parseDnsPatterns(String value) {
        List<String> patterns = new ArrayList<>();
        for (String entry : StringUtils.defaultString(value).split(",")) {
            String e = entry.trim();
            if (e.isEmpty()) {
                continue;
            }
            if (!DNS_PATTERN.matcher(e).matches() || "*".equals(e) || e.startsWith("**")) {
                throw new IllegalArgumentException("graal.run.network-policy.dns-extra-patterns : « " + e + " » n'est pas un motif DNS borné (« * » seul et « ** » refusés)");
            }
            patterns.add(e);
        }
        return List.copyOf(patterns);
    }

    /**
     * Les motifs {@code matchPattern} du DNS d'un run : pour chaque namespace qu'il peut joindre (le sien,
     * la plateforme, les cibles de ses connexions {@code <svc>.<ns>.svc}), {@code *.<ns>.svc.<domaine>}
     * (un service) et {@code *.*.<ns>.svc.<domaine>} (un pod d'un service headless, ex. le maître Spark
     * {@code master.r-<clé>.<ns>.svc.<domaine>}), puis les motifs configurés. {@code *} ne couvre pas le point.
     */
    List<String> dnsPatterns(String namespace, Map<String, Object> root) {
        java.util.Set<String> namespaces = new java.util.LinkedHashSet<>();
        if (StringUtils.isNotBlank(namespace)) {
            namespaces.add(namespace.trim());
        }
        if (StringUtils.isNotBlank(this.platformNamespace)) {
            namespaces.add(this.platformNamespace);
        }
        if (root.get(EXTRA_NAMESPACES) instanceof List<?> targets) {
            for (Object target : targets) {
                if (target instanceof Map<?, ?> m && m.get("namespace") != null) {
                    namespaces.add(String.valueOf(m.get("namespace")));
                }
            }
        }
        List<String> patterns = new ArrayList<>();
        for (String ns : namespaces) {
            if (!DNS_LABEL.matcher(ns).matches()) {
                throw new IllegalArgumentException("Namespace « " + ns + " » : pas un label DNS, motif DNS refusé");
            }
            patterns.add("*." + ns + ".svc." + this.clusterDomain);
            patterns.add("*.*." + ns + ".svc." + this.clusterDomain);
        }
        patterns.addAll(this.dnsExtraPatterns);
        return List.copyOf(patterns);
    }

    /** Les labels des pods de graal-api : seuls à joindre un espace de travail (ADR 0028). */
    Map<String, String> platformApiLabels() {
        return this.platformApiLabels;
    }

    /** {@code k=v[,k=v…]}. */
    static Map<String, String> parseLabels(String value) {
        Map<String, String> labels = new LinkedHashMap<>();
        for (String entry : StringUtils.defaultString(value).split(",")) {
            String e = entry.trim();
            if (e.isEmpty()) {
                continue;
            }
            int eq = e.indexOf('=');
            if (eq <= 0 || eq == e.length() - 1) {
                throw new IllegalArgumentException("graal.run.network-policy.platform-api-labels : « " + e + " » n'est pas k=v");
            }
            labels.put(e.substring(0, eq).trim(), e.substring(eq + 1).trim());
        }
        return Map.copyOf(labels);
    }

    /** Les sorties par adresse de chaque run ({@code egress-cidrs}). */
    public List<EgressCidr> egressCidrs() {
        return this.cidrs;
    }

    /** Le namespace de la plateforme : celui d'où graal-api joint un espace de travail (ADR 0028). */
    String platformNamespace() {
        return this.platformNamespace;
    }

    /** Namespace of the cluster DNS: the only egress of a managed database pod. */
    String dnsNamespace() {
        return this.dnsNamespace;
    }

    static String name(String key) {
        return key + "-run-network";
    }

    static String ciliumName(String key) {
        return key + "-run-fqdn";
    }

    static String ciliumBootName(String key) {
        return key + "-run-fqdn-boot";
    }

    private static final io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext CILIUM =
            new io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext.Builder()
                    .withGroup("cilium.io").withVersion("v2").withKind("CiliumNetworkPolicy")
                    .withPlural("ciliumnetworkpolicies").withNamespaced(true).build();

    /** Les FQDN exacts que ce run ouvre (vide : pas de CiliumNetworkPolicy). */
    @SuppressWarnings("unchecked")
    static List<String> fqdnsOf(Map<String, Object> root) {
        return root.get(EXTRA_FQDNS) instanceof List<?> l ? (List<String>) l : List.of();
    }

    /**
     * La CiliumNetworkPolicy du run sous ce nom ; jamais rendue sans le drapeau. Avec le drapeau, elle l'est
     * pour TOUT run (FQDN ou non) : elle porte seule son DNS (voir {@link #render}).
     */
    io.fabric8.kubernetes.api.model.GenericKubernetesResource renderCilium(FreemarkerRenderer renderer, Map<String, Object> root, String name, String namespace) {
        Map<String, Object> model = new LinkedHashMap<>(root);
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("ciliumName", name);
        policy.put("dnsNamespace", this.dnsNamespace);
        policy.put("fqdns", fqdnsOf(root));
        policy.put("dnsPatterns", this.dnsRestricted ? dnsPatterns(namespace, root) : List.<String>of());
        model.put("networkPolicy", policy);
        return Serialization.unmarshal(renderer.renderFromTemplateAsString(CILIUM_TEMPLATE, model),
                io.fabric8.kubernetes.api.model.GenericKubernetesResource.class);
    }

    static String bootName(String key) {
        return key + "-run-network-boot";
    }

    /**
     * {@code egress-cidrs} : des entrées séparées par des virgules, {@code <cidr>:<port>[+<port>…]}.
     * Ex. {@code 10.0.40.1/32:80+443,10.0.40.10/32:7480}. Une entrée sans port est REFUSÉE au
     * démarrage : « tout port vers ce CIDR » n'est pas « au plus juste ».
     */
    static List<EgressCidr> parseCidrs(String value) {
        List<EgressCidr> result = new ArrayList<>();
        if (StringUtils.isBlank(value)) {
            return result;
        }
        for (String entry : value.split(",")) {
            String e = entry.trim();
            if (e.isEmpty()) {
                continue;
            }
            int sep = e.lastIndexOf(':');
            if (sep <= 0 || !PORTS.matcher(e.substring(sep + 1)).matches()) {
                throw new IllegalArgumentException("graal.run.network-policy.egress-cidrs : « " + e + " » n'est pas <cidr>:<port>[+<port>…]");
            }
            String cidr = e.substring(0, sep);
            if (!CIDR.matcher(cidr).matches()) {
                throw new IllegalArgumentException("graal.run.network-policy.egress-cidrs : « " + cidr + " » n'est pas un CIDR");
            }
            result.add(new EgressCidr(cidr, parsePorts(e.substring(sep + 1), "egress-cidrs")));
        }
        return List.copyOf(result);
    }

    private static List<Integer> parsePorts(String value, String property) {
        if (StringUtils.isBlank(value)) {
            return List.of();
        }
        List<Integer> ports = Arrays.stream(value.split("\\+")).map(String::trim).filter(s -> !s.isEmpty()).map(Integer::valueOf).toList();
        for (Integer port : ports) {
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("graal.run.network-policy." + property + " : port hors bornes " + port);
            }
        }
        return ports;
    }

    /** Le modèle {@code networkPolicy} du gabarit. */
    Map<String, Object> model(String name, String ingressNamespace) {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("name", name);
        if (StringUtils.isNotBlank(ingressNamespace)) {
            model.put("ingressNamespace", ingressNamespace.trim());
        }
        model.put("dnsNamespace", this.dnsNamespace);
        model.put("platformNamespace", this.platformNamespace);
        model.put("platformPorts", this.platformPorts);
        // Des Map, pas les records : l'enveloppe FreeMarker du projet n'expose pas leurs composants.
        model.put("cidrs", this.cidrs.stream().map(c -> Map.of("cidr", c.cidr(), "ports", c.ports())).toList());
        model.put("namespaces", List.of());
        return model;
    }

    @SuppressWarnings("unchecked")
    NetworkPolicy render(FreemarkerRenderer renderer, Map<String, Object> root, String name, String ingressNamespace) {
        Map<String, Object> model = new LinkedHashMap<>(root);
        Map<String, Object> policy = model(name, ingressNamespace);
        if (root.get(EXTRA_EGRESS) instanceof List<?> extra && !extra.isEmpty()) {
            List<Object> cidrs = new java.util.ArrayList<>((List<Object>) policy.get("cidrs"));
            cidrs.addAll(extra);
            policy.put("cidrs", cidrs);
        }
        if (root.get(EXTRA_NAMESPACES) instanceof List<?> namespaces && !namespaces.isEmpty()) {
            policy.put("namespaces", namespaces);
        }
        // Cilium : le DNS (avec son L7) vit dans la CiliumNetworkPolicy du run, jamais ici sans L7 (union des policies).
        policy.put("dnsInCilium", this.cilium && this.dnsRestricted);
        model.put("networkPolicy", policy);
        return Serialization.unmarshal(renderer.renderFromTemplateAsString(TEMPLATE, model), NetworkPolicy.class);
    }

    /**
     * Crée l'isolation du run, puis ce qui porte ses pods ({@code deployer}), dans l'ordre décrit
     * en tête de classe. Rend le propriétaire (le Job, le Deployment…).
     *
     * @param ingressNamespace un namespace admis en ENTRÉE en plus du run (la plateforme, pour un espace de travail, un
     *                         endpoint ou un flux géré, borné par {@code ingressPodLabels}) ; {@code null} pour un run
     *                         de job, qui n'accepte que son propre run — job continu compris depuis le 2026-11-26 (plus
     *                         d'Ingress, ADR 0018)
     */
    HasMetadata deploy(KubernetesClient client, FreemarkerRenderer renderer, Map<String, Object> root, String namespace,
                       String key, String ingressNamespace, Supplier<HasMetadata> deployer) {
        if (!this.enabled) {
            return deployer.get();
        }
        NetworkPolicy boot = render(renderer, root, bootName(key), ingressNamespace);
        // 1. L'amorce. Un refus ici arrête le run AVANT tout pod.
        client.network().v1().networkPolicies().inNamespace(namespace).resource(boot).create();
        // 1 bis. L'amorce Cilium : même cycle de vie. Avec `dns-restricted`, TOUT run a sa CiliumNetworkPolicy (le
        // DNS y est seul, la NetworkPolicy ne l'ouvre plus) ; avec `cilium` seul, seulement s'il y a des FQDN
        // (comportement d'avant le correctif) ; sans drapeau, aucune ne part (le refus 501 d'une
        // connexion `http` est déjà levé en amont, RunConnections#requireFqdnSupport, jamais un repli en /32).
        boolean fqdn = this.cilium && (this.dnsRestricted || !fqdnsOf(root).isEmpty());
        io.fabric8.kubernetes.api.model.GenericKubernetesResource ciliumBoot = null;
        if (fqdn) {
            ciliumBoot = renderCilium(renderer, root, ciliumBootName(key), namespace);
            try {
                client.genericKubernetesResources(CILIUM).inNamespace(namespace).resource(ciliumBoot).create();
            } catch (RuntimeException e) {
                deleteQuietly(client, namespace, bootName(key));
                throw e;
            }
        }

        // 2. Le Job. S'il échoue, l'amorce n'a plus rien à protéger.
        HasMetadata owner;
        try {
            owner = deployer.get();
        } catch (RuntimeException e) {
            deleteQuietly(client, namespace, bootName(key));
            deleteCiliumQuietly(client, namespace, ciliumBootName(key), fqdn);
            throw e;
        }
        if (owner == null || owner.getMetadata() == null || owner.getMetadata().getUid() == null) {
            // Sans uid, pas d'ownerReference : l'amorce reste, et le ménage par labels la balaiera.
            log.warn("Run {} : le propriétaire créé n'a pas d'uid, la NetworkPolicy {} reste sans propriétaire", key, bootName(key));
            return owner;
        }

        // 3. La policy définitive, possédée par le Job : le GC la supprime avec lui.
        NetworkPolicy owned = new NetworkPolicyBuilder(boot)
                .editMetadata()
                .withName(name(key))
                .withOwnerReferences(new OwnerReferenceBuilder()
                        .withApiVersion(owner.getApiVersion())
                        .withKind(owner.getKind())
                        .withName(owner.getMetadata().getName())
                        .withUid(owner.getMetadata().getUid())
                        .build())
                .endMetadata()
                .build();
        try {
            client.network().v1().networkPolicies().inNamespace(namespace).resource(owned).create();
        } catch (RuntimeException e) {
            // Pas de run à moitié isolé : on retire le Job (ses pods partent avec lui), puis l'amorce.
            log.error("Run {} : NetworkPolicy {} refusée, le {} {} est supprimé", key, name(key), owner.getKind(), owner.getMetadata().getName(), e);
            try {
                client.resource(owner).inNamespace(namespace).withPropagationPolicy(DeletionPropagation.BACKGROUND).delete();
            } catch (RuntimeException deletion) {
                log.error("Run {} : suppression du {} {} impossible", key, owner.getKind(), owner.getMetadata().getName(), deletion);
            }
            deleteQuietly(client, namespace, bootName(key));
            deleteCiliumQuietly(client, namespace, ciliumBootName(key), fqdn);
            throw e;
        }
        if (fqdn) {
            // 3 bis. La CiliumNetworkPolicy définitive, possédée par le Job comme la NetworkPolicy.
            io.fabric8.kubernetes.api.model.GenericKubernetesResource ownedCilium = renderCilium(renderer, root, ciliumName(key), namespace);
            ownedCilium.getMetadata().setOwnerReferences(owned.getMetadata().getOwnerReferences());
            try {
                client.genericKubernetesResources(CILIUM).inNamespace(namespace).resource(ownedCilium).create();
            } catch (RuntimeException e) {
                log.error("Run {} : CiliumNetworkPolicy {} refusée, le {} {} est supprimé", key, ciliumName(key), owner.getKind(), owner.getMetadata().getName(), e);
                try {
                    client.resource(owner).inNamespace(namespace).withPropagationPolicy(DeletionPropagation.BACKGROUND).delete();
                } catch (RuntimeException deletion) {
                    log.error("Run {} : suppression du {} {} impossible", key, owner.getKind(), owner.getMetadata().getName(), deletion);
                }
                deleteQuietly(client, namespace, bootName(key));
                deleteCiliumQuietly(client, namespace, ciliumBootName(key), true);
                throw e;
            }
            deleteCiliumQuietly(client, namespace, ciliumBootName(key), true);
        }

        // 4. L'amorce n'a plus d'objet.
        deleteQuietly(client, namespace, bootName(key));
        return owner;
    }

    private static void deleteCiliumQuietly(KubernetesClient client, String namespace, String name, boolean fqdn) {
        if (!fqdn) {
            return;
        }
        try {
            client.genericKubernetesResources(CILIUM).inNamespace(namespace).withName(name).delete();
        } catch (RuntimeException e) {
            log.warn("CiliumNetworkPolicy {} : suppression impossible (le ménage par labels du run la reprendra)", name, e);
        }
    }

    private static void deleteQuietly(KubernetesClient client, String namespace, String name) {
        try {
            client.network().v1().networkPolicies().inNamespace(namespace).withName(name).delete();
        } catch (RuntimeException e) {
            log.warn("NetworkPolicy {} : suppression impossible (le ménage par labels du run la reprendra)", name, e);
        }
    }
}

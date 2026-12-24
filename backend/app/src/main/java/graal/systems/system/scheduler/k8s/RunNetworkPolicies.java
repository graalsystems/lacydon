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
 * ONE NetworkPolicy PER RUN in {@code graal-run} (ADR 0019; review of 2026-09-28, §2.2.3).
 *
 * <h2>Before the pods, and owned by the Job</h2>
 * <p>Two requirements that apparently contradict each other: the policy must exist BEFORE the first pod
 * of the run, and carry an {@code ownerReference} to the Job, so that the Kubernetes garbage collector
 * deletes it with the Job (TTL, kill, deletion). But the Job's {@code uid} only exists
 * after its creation, the Role grants neither {@code update} nor {@code patch} on NetworkPolicies
 * (infra PR #756), nor {@code patch} on Jobs (a suspended Job could not be resumed).
 * Hence four actions, which only use {@code create} and {@code delete}:</p>
 * <ol>
 *   <li>{@code create} the BOOTSTRAP policy ({@code <key>-run-network-boot}), without an owner;
 *       a refusal (403 before the infra PR, admission…) fails the run BEFORE the Job: a run without
 *       a policy does not start (ADR 0019, consequences);</li>
 *   <li>{@code create} the Job (or the Deployment, the TFJob…);</li>
 *   <li>{@code create} the SAME policy under its final name ({@code <key>-run-network}), with
 *       the {@code ownerReference} to the Job;</li>
 *   <li>{@code delete} the bootstrap one.</li>
 * </ol>
 * <p>NetworkPolicies add up: between 2 and 4, two identical policies are worth a single one.
 * So no pod of the run exists without its isolation. If the process dies between 1 and 4, the bootstrap
 * policy remains: it carries the run's labels ({@code run_id}…), which {@code cleanForRun} and the cleanup of
 * {@code cleanTarget} sweep up.</p>
 *
 * <h2>What it allows</h2>
 * <p>The {@code network-policies-run.yaml.ftl} template says it line by line. Settings:
 * {@code graal.run.network-policy.*} ({@code application.yml}). ⚠️ A NetworkPolicy can only
 * ADD permissions: as long as the operator's base policy opens intra-namespace traffic in
 * {@code graal-run}, this policy isolates nothing (ADR 0019, decision 2).</p>
 * <p>DNS (ADR 0083, addendum 2026-11-02): with `dns-restricted` (and Cilium), the NetworkPolicy opens no port
 * 53 (its union with the CNP's L7 rule made it an exfiltration channel); the CNP, set for every run, carries
 * DNS alone.</p>
 */
@Slf4j
@Component
public class RunNetworkPolicies {

    /** The label that designates the pods of a run. Set by the templates, kept out of user labels. */
    public static final String RUN_LABEL = "graal.systems/run-id";
    /**
     * Model key: egresses SPECIFIC to this run ({@code [{cidr, ports}]}), on top of those of the
     * platform — today the destinations of the secrets of a low-code DAG ({@link LowCodeEgress}).
     */
    public static final String EXTRA_EGRESS = "runExtraEgress";
    /**
     * Model key: egresses SPECIFIC to this run to a namespace of the cluster ({@code [{namespace, ports}]}),
     * for connections whose host is {@code <svc>.<ns>.svc} (lot L1, ADR 0083).
     */
    public static final String EXTRA_NAMESPACES = "runExtraNamespaces";
    /** Model key: the exact FQDNs ({@code http} connections) of this run, opened by the CiliumNetworkPolicy. */
    public static final String EXTRA_FQDNS = "runExtraFqdns";
    static final String TEMPLATE = "network-policies-run.yaml.ftl";
    static final String CILIUM_TEMPLATE = "cilium-network-policy-run.yaml.ftl";

    private static final Pattern CIDR = Pattern.compile("^[0-9a-fA-F:.]+/\\d{1,3}$");
    private static final Pattern DNS_LABEL = Pattern.compile("^[a-z0-9]([-a-z0-9]*[a-z0-9])?$");
    /** A domain (cluster-domain): DNS labels separated by dots. */
    private static final Pattern DOMAIN = Pattern.compile("^[a-z0-9]([-a-z0-9]*[a-z0-9])?(\\.[a-z0-9]([-a-z0-9]*[a-z0-9])?)*$");
    /** A Cilium DNS pattern: letters, digits, hyphen, underscore, dot and {@code *}. */
    private static final Pattern DNS_PATTERN = Pattern.compile("^[-a-zA-Z0-9_.*]+$");
    private static final Pattern PORTS = Pattern.compile("^\\d{1,5}(\\+\\d{1,5})*$");

    @Getter
    private final boolean enabled;
    private final String dnsNamespace;
    private final String platformNamespace;
    private final List<Integer> platformPorts;
    private final List<EgressCidr> cidrs;
    private final Map<String, String> platformApiLabels;
    /** The cluster domain (suffix of {@code <svc>.<ns>.svc.<domain>}), for the DNS patterns of the CNP. */
    private final String clusterDomain;
    /** Extra Cilium DNS patterns (e.g. an S3/RGW by name): {@code graal.run.network-policy.dns-extra-patterns}. */
    private final List<String> dnsExtraPatterns;
    /** True: the cluster has Cilium and {@code http} connections open a CiliumNetworkPolicy (501 otherwise). */
    @Getter
    @org.springframework.beans.factory.annotation.Value("${graal.run.network-policy.cilium:false}")
    @lombok.Setter
    private boolean cilium;
    /**
     * True: the run's DNS lives ONLY in the CiliumNetworkPolicy (NetworkPolicy without 53, CNP for every run, L7
     * DNS with the cluster's patterns). Requires {@code cilium} and, on the Cilium side, {@code
     * tofqdns-dns-reject-response-code: nameError} (ADR 0083, addendum 2026-11-02): with {@code refused}, glibc
     * stops the search list at the first refusal. False: unchanged.
     */
    @Getter
    @org.springframework.beans.factory.annotation.Value("${graal.run.network-policy.dns-restricted:false}")
    @lombok.Setter
    private boolean dnsRestricted;

    /** An egress by CIDR, on named TCP ports: never "all ports". */
    public record EgressCidr(String cidr, List<Integer> ports) {
    }

    /** The constructor from before the DNS fix (domain {@code cluster.local}, no extra pattern). */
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
            throw new IllegalArgumentException("graal.run.network-policy.cluster-domain: '" + this.clusterDomain + "' is not a domain");
        }
        this.dnsExtraPatterns = parseDnsPatterns(dnsExtraPatterns);
        if (!enabled) {
            log.warn("Per-run NetworkPolicy DISABLED (graal.run.network-policy.enabled=false): the run pods of graal-run are NOT isolated from one another");
        }
    }

    /** The defaults of {@code application.yml}: for adapters built by hand (tests). */
    public static RunNetworkPolicies defaults() {
        return new RunNetworkPolicies(true, "kube-system", "graal", "8080", "", "app=graal-api");
    }

    /** {@code p[,p…]}: Cilium DNS patterns ({@code matchPattern}), refused at startup if they leave the DNS alphabet. */
    static List<String> parseDnsPatterns(String value) {
        List<String> patterns = new ArrayList<>();
        for (String entry : StringUtils.defaultString(value).split(",")) {
            String e = entry.trim();
            if (e.isEmpty()) {
                continue;
            }
            if (!DNS_PATTERN.matcher(e).matches() || "*".equals(e) || e.startsWith("**")) {
                throw new IllegalArgumentException("graal.run.network-policy.dns-extra-patterns: '" + e + "' is not a bounded DNS pattern ('*' alone and '**' refused)");
            }
            patterns.add(e);
        }
        return List.copyOf(patterns);
    }

    /**
     * The {@code matchPattern} patterns of a run's DNS: for each namespace it can reach (its own,
     * the platform's, the targets of its {@code <svc>.<ns>.svc} connections), {@code *.<ns>.svc.<domain>}
     * (a service) and {@code *.*.<ns>.svc.<domain>} (a pod of a headless service, e.g. the Spark master
     * {@code master.r-<key>.<ns>.svc.<domain>}), then the configured patterns. {@code *} does not cover the dot.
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
                throw new IllegalArgumentException("Namespace '" + ns + "': not a DNS label, DNS pattern refused");
            }
            patterns.add("*." + ns + ".svc." + this.clusterDomain);
            patterns.add("*.*." + ns + ".svc." + this.clusterDomain);
        }
        patterns.addAll(this.dnsExtraPatterns);
        return List.copyOf(patterns);
    }

    /** The labels of the graal-api pods: the only ones to reach a workspace (ADR 0028). */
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
                throw new IllegalArgumentException("graal.run.network-policy.platform-api-labels: '" + e + "' is not k=v");
            }
            labels.put(e.substring(0, eq).trim(), e.substring(eq + 1).trim());
        }
        return Map.copyOf(labels);
    }

    /** The address-based egresses of every run ({@code egress-cidrs}). */
    public List<EgressCidr> egressCidrs() {
        return this.cidrs;
    }

    /** The platform namespace: the one from which graal-api reaches a workspace (ADR 0028). */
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

    /** The exact FQDNs that this run opens (empty: no CiliumNetworkPolicy). */
    @SuppressWarnings("unchecked")
    static List<String> fqdnsOf(Map<String, Object> root) {
        return root.get(EXTRA_FQDNS) instanceof List<?> l ? (List<String>) l : List.of();
    }

    /**
     * The run's CiliumNetworkPolicy under this name; never rendered without the flag. With the flag, it is
     * rendered for EVERY run (FQDN or not): it carries the run's DNS alone (see {@link #render}).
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
     * {@code egress-cidrs}: comma-separated entries, {@code <cidr>:<port>[+<port>…]}.
     * E.g. {@code 10.0.40.1/32:80+443,10.0.40.10/32:7480}. An entry without a port is REFUSED at
     * startup: "any port to this CIDR" is not "least privilege".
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
                throw new IllegalArgumentException("graal.run.network-policy.egress-cidrs: '" + e + "' is not <cidr>:<port>[+<port>…]");
            }
            String cidr = e.substring(0, sep);
            if (!CIDR.matcher(cidr).matches()) {
                throw new IllegalArgumentException("graal.run.network-policy.egress-cidrs: '" + cidr + "' is not a CIDR");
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
                throw new IllegalArgumentException("graal.run.network-policy." + property + ": port out of range " + port);
            }
        }
        return ports;
    }

    /** The {@code networkPolicy} model of the template. */
    Map<String, Object> model(String name, String ingressNamespace) {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("name", name);
        if (StringUtils.isNotBlank(ingressNamespace)) {
            model.put("ingressNamespace", ingressNamespace.trim());
        }
        model.put("dnsNamespace", this.dnsNamespace);
        model.put("platformNamespace", this.platformNamespace);
        model.put("platformPorts", this.platformPorts);
        // Maps, not records: the project's FreeMarker wrapper does not expose their components.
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
        // Cilium: DNS (with its L7) lives in the run's CiliumNetworkPolicy, never here without L7 (union of policies).
        policy.put("dnsInCilium", this.cilium && this.dnsRestricted);
        model.put("networkPolicy", policy);
        return Serialization.unmarshal(renderer.renderFromTemplateAsString(TEMPLATE, model), NetworkPolicy.class);
    }

    /**
     * Creates the run's isolation, then what carries its pods ({@code deployer}), in the order described
     * at the top of the class. Returns the owner (the Job, the Deployment…).
     *
     * @param ingressNamespace a namespace allowed INBOUND on top of the run (the platform, for a workspace, an
     *                         endpoint or a managed stream, bounded by {@code ingressPodLabels}); {@code null} for
     *                         a job run, which only accepts its own run — continuous job included since 2026-11-26
     *                         (no more Ingress, ADR 0018)
     */
    HasMetadata deploy(KubernetesClient client, FreemarkerRenderer renderer, Map<String, Object> root, String namespace,
                       String key, String ingressNamespace, Supplier<HasMetadata> deployAction) {
        if (!this.enabled) {
            return deployAction.get();
        }
        NetworkPolicy boot = render(renderer, root, bootName(key), ingressNamespace);
        // 1. The bootstrap. A refusal here stops the run BEFORE any pod.
        client.network().v1().networkPolicies().inNamespace(namespace).resource(boot).create();
        // 1 bis. The Cilium bootstrap: same life cycle. With `dns-restricted`, EVERY run has its CiliumNetworkPolicy
        // (DNS is only there, the NetworkPolicy no longer opens it); with `cilium` alone, only if there are FQDNs
        // (behavior from before the fix); without a flag, none is sent (the 501 refusal of an
        // `http` connection is already raised upstream, RunConnections#requireFqdnSupport, never a fallback to /32).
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

        // 2. The Job. If it fails, the bootstrap has nothing left to protect.
        HasMetadata owner;
        try {
            owner = deployAction.get();
        } catch (RuntimeException e) {
            deleteQuietly(client, namespace, bootName(key));
            deleteCiliumQuietly(client, namespace, ciliumBootName(key), fqdn);
            throw e;
        }
        if (owner == null || owner.getMetadata() == null || owner.getMetadata().getUid() == null) {
            // Without a uid, no ownerReference: the bootstrap stays, and the label-based cleanup will sweep it up.
            log.warn("Run {}: the created owner has no uid, NetworkPolicy {} stays without an owner", key, bootName(key));
            return owner;
        }

        // 3. The final policy, owned by the Job: the GC deletes it with it.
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
            // No half-isolated run: we remove the Job (its pods go with it), then the bootstrap.
            log.error("Run {}: NetworkPolicy {} refused, {} {} is deleted", key, name(key), owner.getKind(), owner.getMetadata().getName(), e);
            try {
                client.resource(owner).inNamespace(namespace).withPropagationPolicy(DeletionPropagation.BACKGROUND).delete();
            } catch (RuntimeException deletion) {
                log.error("Run {}: cannot delete the {} {}", key, owner.getKind(), owner.getMetadata().getName(), deletion);
            }
            deleteQuietly(client, namespace, bootName(key));
            deleteCiliumQuietly(client, namespace, ciliumBootName(key), fqdn);
            throw e;
        }
        if (fqdn) {
            // 3 bis. The final CiliumNetworkPolicy, owned by the Job like the NetworkPolicy.
            io.fabric8.kubernetes.api.model.GenericKubernetesResource ownedCilium = renderCilium(renderer, root, ciliumName(key), namespace);
            ownedCilium.getMetadata().setOwnerReferences(owned.getMetadata().getOwnerReferences());
            try {
                client.genericKubernetesResources(CILIUM).inNamespace(namespace).resource(ownedCilium).create();
            } catch (RuntimeException e) {
                log.error("Run {}: CiliumNetworkPolicy {} refused, {} {} is deleted", key, ciliumName(key), owner.getKind(), owner.getMetadata().getName(), e);
                try {
                    client.resource(owner).inNamespace(namespace).withPropagationPolicy(DeletionPropagation.BACKGROUND).delete();
                } catch (RuntimeException deletion) {
                    log.error("Run {}: cannot delete the {} {}", key, owner.getKind(), owner.getMetadata().getName(), deletion);
                }
                deleteQuietly(client, namespace, bootName(key));
                deleteCiliumQuietly(client, namespace, ciliumBootName(key), true);
                throw e;
            }
            deleteCiliumQuietly(client, namespace, ciliumBootName(key), true);
        }

        // 4. The bootstrap has no purpose left.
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
            log.warn("CiliumNetworkPolicy {}: deletion impossible (the run's label-based cleanup will take it up)", name, e);
        }
    }

    private static void deleteQuietly(KubernetesClient client, String namespace, String name) {
        try {
            client.network().v1().networkPolicies().inNamespace(namespace).withName(name).delete();
        } catch (RuntimeException e) {
            log.warn("NetworkPolicy {}: deletion impossible (the run's label-based cleanup will take it up)", name, e);
        }
    }
}

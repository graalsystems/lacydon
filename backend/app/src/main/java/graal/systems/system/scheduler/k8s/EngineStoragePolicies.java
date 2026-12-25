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
import graal.systems.system.DataWarehouse;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyBuilder;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyEgressRule;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyEgressRuleBuilder;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyPortBuilder;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Where a dedicated SQL engine reads the files of its tables: the addresses of the object storage, in NetworkPolicies of
 * their own (ADR 0113, point 5).
 *
 * <p>The storage is known by a name and a NetworkPolicy only knows addresses. An address changes (a pod created again,
 * another machine, a failover), and a rule written once closes the lake for good: these policies follow the name. The
 * policy that ISOLATES the engine is another one, and it never changes.</p>
 *
 * <p>The Role of graal-api creates and deletes NetworkPolicies, it modifies none (ADR 0019), and policies add up. So the
 * addresses the name gives now are opened by one more policy, and a policy is deleted {@link #KEPT} after the next one was
 * created: a name may give its addresses in turn, and what was opened in the last hour stays open. Whatever two replicas
 * do at the same moment, the worst is a storage closed until the next pass: none of these policies isolates anything.</p>
 */
final class EngineStoragePolicies {

    /** How long a policy outlives the creation of the next one. */
    static final Duration KEPT = Duration.ofHours(1);

    private EngineStoragePolicies() {
    }

    /** What a pass has to do: open the addresses given now, delete the policies that are over. */
    record Change(boolean open, List<String> over) {
    }

    /** {@code engine}: the name of the engine's objects; {@code addresses}: what {@link LowCodeEgress} resolved. */
    static Change change(String engine, List<Map<String, Object>> addresses, Collection<NetworkPolicy> present, Instant now) {
        List<NetworkPolicy> policies = present.stream()
                .filter(policy -> policy.getMetadata().getName().startsWith(prefix(engine)))
                .sorted(Comparator.comparing(EngineStoragePolicies::created))
                .toList();
        Instant recent = now.minus(KEPT);
        Set<String> wanted = opened(addresses);
        Set<String> openRecently = new TreeSet<>();
        policies.stream().filter(policy -> created(policy).isAfter(recent)).map(EngineStoragePolicies::opened).forEach(openRecently::addAll);
        boolean open = !openRecently.containsAll(wanted) && (policies.isEmpty() || !opened(policies.getLast()).equals(wanted));
        List<String> over = new ArrayList<>();
        for (int i = 0; i + 1 < policies.size(); i++) {
            if (!created(policies.get(i + 1)).isAfter(recent)) {
                over.add(policies.get(i).getMetadata().getName());
            }
        }
        return new Change(open, over);
    }

    /** One more policy for the pods of the engine: these addresses, each on its port, and nothing else. The cluster names it. */
    static NetworkPolicy policy(Tenant tenant, DataWarehouse dataWarehouse, String namespace, List<Map<String, Object>> addresses,
                                OwnerReference coordinator) {
        String engine = KubernetesManagedSqlEngineSchedulerAdapter.resourceName(dataWarehouse.getId());
        return new NetworkPolicyBuilder()
                .withNewMetadata()
                .withGenerateName(prefix(engine))
                .withNamespace(namespace)
                .withLabels(KubernetesManagedSqlEngineSchedulerAdapter.labels(tenant, dataWarehouse))
                .withOwnerReferences(coordinator)
                .endMetadata()
                .withNewSpec()
                .withNewPodSelector().addToMatchLabels("app", engine).endPodSelector()
                .withPolicyTypes("Egress")
                .withEgress(addresses.stream().map(EngineStoragePolicies::rule).toList())
                .endSpec()
                .build();
    }

    private static String prefix(String engine) {
        return engine + "-storage-";
    }

    private static NetworkPolicyEgressRule rule(Map<String, Object> address) {
        return new NetworkPolicyEgressRuleBuilder()
                .addNewTo().withNewIpBlock().withCidr((String) address.get("cidr")).endIpBlock().endTo()
                .withPorts(ports(address).stream()
                        .map(port -> new NetworkPolicyPortBuilder().withProtocol("TCP").withPort(new IntOrString(port)).build())
                        .toList())
                .build();
    }

    @SuppressWarnings("unchecked")
    private static List<Integer> ports(Map<String, Object> address) {
        return (List<Integer>) address.get("ports");
    }

    /** {@code cidr port}, one entry per port. */
    static Set<String> opened(List<Map<String, Object>> addresses) {
        Set<String> opened = new TreeSet<>();
        addresses.forEach(address -> ports(address).forEach(port -> opened.add(address.get("cidr") + " " + port)));
        return opened;
    }

    private static Set<String> opened(NetworkPolicy policy) {
        Set<String> opened = new TreeSet<>();
        for (NetworkPolicyEgressRule rule : policy.getSpec().getEgress()) {
            rule.getTo().stream().filter(peer -> peer.getIpBlock() != null).forEach(peer ->
                    rule.getPorts().forEach(port -> opened.add(peer.getIpBlock().getCidr() + " " + port.getPort().getIntVal())));
        }
        return opened;
    }

    private static Instant created(NetworkPolicy policy) {
        return Instant.parse(policy.getMetadata().getCreationTimestamp());
    }
}

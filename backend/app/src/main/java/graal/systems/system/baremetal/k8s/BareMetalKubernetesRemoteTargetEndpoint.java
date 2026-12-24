package graal.systems.system.baremetal.k8s;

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

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import graal.systems.system.*;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.core.ByteCapacity;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.Quantity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.unit.DataSize;
import reactor.cache.CacheMono;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Signal;

import java.util.List;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class BareMetalKubernetesRemoteTargetEndpoint implements RemoteTargetEndpoint {

    private final KubernetesClientFactory kubernetesClientFactory;
    private final graal.systems.k8s.NamespaceUtils namespaceUtils;

    // 60 s: the "current" value of a quota moves at every run; a cache without expiry froze it.
    private Cache<Infrastructure, TargetInfo> cache = CacheBuilder.newBuilder().expireAfterWrite(java.time.Duration.ofSeconds(60)).build();

    @Override
    public Mono<TargetInfo> getTargetInfo(Tenant tenant, Infrastructure infrastructure) {
        return CacheMono
                .lookup(key -> Mono.justOrEmpty(this.cache.getIfPresent(infrastructure))
                        .map(Signal::next), infrastructure)
                .onCacheMissResume(loadTargetInfo(tenant, infrastructure))
                .andWriteWith((key, signal) -> Mono.fromRunnable(() ->
                        Optional.ofNullable(signal.get())
                                .ifPresent(value -> this.cache.put(key, value))));
    }

    private Mono<TargetInfo> loadTargetInfo(Tenant tenant, Infrastructure infrastructure) {
        KubernetesTarget target = (KubernetesTarget) infrastructure.getTarget();
        return this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
            List<Node> nodes;
            try {
                nodes = kubernetesClient.nodes().list().getItems();
            } catch (io.fabric8.kubernetes.client.KubernetesClientException e) {
                if (e.getCode() != 403) {
                    throw e;
                }
                // Rule 4 (CLAUDE.md): graal-api has no cluster-wide permission. Without `list nodes`,
                // the capacity that counts for the tenant is that of THEIR execution namespace: the
                // ResourceQuota (cap and used). Before (dev, 2026-10-19): 500 on GET /capacity.
                return fromQuota(kubernetesClient, this.namespaceUtils.getRunNamespace(tenant, target));
            }
            int cpu = nodes.stream().mapToInt(n -> Integer.valueOf(n.getStatus().getAllocatable().get("cpu").getAmount())).sum();
            long memoryInKB = nodes.stream().mapToLong(n -> getMemoryInKB(n)).sum();

            TargetInfo data = new TargetInfo();
            data.setTotalCpus(new Capacity(cpu, cpu, 1));
            data.setTotalMemory(new ByteCapacity(DataSize.ofKilobytes(memoryInKB), DataSize.ofKilobytes(memoryInKB), DataSize.ofGigabytes(1)));
            data.setAvailabilityZones(List.of("main"));
            data.setTotalNodes(new Capacity(nodes.size(), nodes.size(), 1));
            return data;
        });
    }

    /**
     * The capacity read from the namespace ResourceQuota: min 0, max = cap, current = used. Without a readable
     * quota: empty.
     */
    static TargetInfo fromQuota(io.fabric8.kubernetes.client.KubernetesClient kubernetesClient, String namespace) {
        TargetInfo data = new TargetInfo();
        data.setAvailabilityZones(List.of("main"));
        List<io.fabric8.kubernetes.api.model.ResourceQuota> quotas;
        try {
            quotas = kubernetesClient.resourceQuotas().inNamespace(namespace).list().getItems();
        } catch (io.fabric8.kubernetes.client.KubernetesClientException e) {
            if (e.getCode() != 403) {
                throw e;
            }
            log.warn("Capacity: neither the nodes nor the quota of {} are readable by graal-api (RBAC)", namespace);
            return data;
        }
        double cpuMax = 0, cpuUsed = 0;
        long memMax = 0, memUsed = 0;
        for (io.fabric8.kubernetes.api.model.ResourceQuota quota : quotas) {
            if (quota.getStatus() == null) {
                continue;
            }
            java.util.Map<String, Quantity> hard = quota.getStatus().getHard() == null ? java.util.Map.of() : quota.getStatus().getHard();
            java.util.Map<String, Quantity> used = quota.getStatus().getUsed() == null ? java.util.Map.of() : quota.getStatus().getUsed();
            cpuMax += cores(hard.get("limits.cpu"));
            cpuUsed += cores(used.get("limits.cpu"));
            memMax += bytes(hard.get("limits.memory"));
            memUsed += bytes(used.get("limits.memory"));
        }
        if (cpuMax > 0) {
            data.setTotalCpus(new Capacity(0, cpuMax, cpuUsed));
        }
        if (memMax > 0) {
            data.setTotalMemory(new ByteCapacity(DataSize.ofBytes(0), DataSize.ofBytes(memMax), DataSize.ofBytes(memUsed)));
        }
        return data;
    }

    static double cores(Quantity q) {
        return q == null ? 0 : Quantity.getAmountInBytes(q).doubleValue();
    }

    static long bytes(Quantity q) {
        return q == null ? 0 : Quantity.getAmountInBytes(q).longValue();
    }

    private Long getMemoryInKB(Node n) {
        Quantity memory = n.getStatus().getAllocatable().get("memory");
        switch (memory.getFormat()) {
            case "Ki":
                return Long.valueOf(memory.getAmount().replace("Ki", ""));
            case "Mi":
                return Long.valueOf(memory.getAmount().replace("Mi", "")) * (1024);
            case "Gi":
                return Long.valueOf(memory.getAmount().replace("Gi", "")) * (1024 * 1024);
            default:
                return 0L;
        }
    }

    @Override
    public boolean isSupported(Tenant tenant, Infrastructure infrastructure) {
        return infrastructure.getTarget() instanceof KubernetesTarget && ((KubernetesTarget) infrastructure.getTarget()).getSubtype().equals("baremetal");
    }
}

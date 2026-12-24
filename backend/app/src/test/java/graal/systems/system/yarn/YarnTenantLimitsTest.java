package graal.systems.system.yarn;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Quotas;
import graal.systems.core.Tenant;
import graal.systems.system.Quota;
import graal.systems.system.adapter.YarnContainerSchedulerAdapter.ContainerSpec;
import graal.systems.system.port.QuotaManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import java.util.List;

/**
 * ADR 0105, lot H7: the YARN bridge's caps per tenant ({@code yarn.*} quotas), never above the global setting
 * (8 containers of 4096 MiB and 2 vCPU by default).
 */
class YarnTenantLimitsTest {

    private static Quota quota(String key, int limit) {
        Quota quota = new Quota();
        quota.setKey(key);
        quota.setScope("tenant");
        quota.setLimit(limit);
        return quota;
    }

    private static YarnApplications apps(Quota... quotas) {
        QuotaManagerInputPort port = Mockito.mock(QuotaManagerInputPort.class);
        Mockito.when(port.findQuotaLimitsForTenantOrSkuOrDefault(Mockito.any())).thenReturn(Flux.just(quotas));
        return new YarnApplications(null, new YarnBridgeSettings("graal-yarn-bridge:8032", 10020, 3600, "img", 600),
                null, null, null, null, null).withQuotas(() -> port);
    }

    private static List<ContainerSpec> specs(int count, long memoryMb, int vcores) {
        return java.util.stream.IntStream.range(0, count).mapToObj(i -> new ContainerSpec("c" + i, memoryMb, vcores)).toList();
    }

    @Test
    @DisplayName("tenant caps lower than the setting: number, memory and vCPU refused with explicit 400")
    void tenantLimitsBelowTheSetting() {
        YarnApplications apps = apps(quota(Quotas.YARN_CONTAINERS_MAX, 2), quota(Quotas.YARN_CONTAINER_MEMORY_MAX, 2048),
                quota(Quotas.YARN_CONTAINER_VCORES_MAX, 1), quota(Quotas.RUNS_CPU_MAX, 1));
        StepVerifier.create(apps.withinTenantLimits(new Tenant(), specs(2, 2048, 1))).expectNext(2).verifyComplete();
        StepVerifier.create(apps.withinTenantLimits(new Tenant(), specs(3, 1024, 1)))
                .expectErrorMatches(e -> e instanceof YarnApplications.YarnError y && y.status == 400
                        && y.getMessage().contains("yarn.containers.max = 2")).verify();
        StepVerifier.create(apps.withinTenantLimits(new Tenant(), specs(1, 3072, 1)))
                .expectErrorMatches(e -> e.getMessage().contains("yarn.container.memory-mb.max = 2048")).verify();
        StepVerifier.create(apps.withinTenantLimits(new Tenant(), specs(1, 1024, 2)))
                .expectErrorMatches(e -> e.getMessage().contains("yarn.container.vcores.max = 1")).verify();
    }

    @Test
    @DisplayName("a tenant cap ABOVE the setting does not raise it; without quota or port, the setting alone")
    void theSettingStaysTheUpperBound() {
        YarnApplications generous = apps(quota(Quotas.YARN_CONTAINERS_MAX, 64), quota(Quotas.YARN_CONTAINER_MEMORY_MAX, 65536));
        StepVerifier.create(generous.withinTenantLimits(new Tenant(), specs(9, 1024, 1)))
                .expectErrorMatches(e -> e.getMessage().contains("yarn.containers.max = 8")).verify();
        StepVerifier.create(generous.withinTenantLimits(new Tenant(), specs(1, 8192, 1)))
                .expectErrorMatches(e -> e.getMessage().contains("= 4096")).verify();
        StepVerifier.create(apps().withinTenantLimits(new Tenant(), specs(8, 4096, 2))).expectNextCount(1).verifyComplete();
        YarnApplications withoutPort = new YarnApplications(null,
                new YarnBridgeSettings("graal-yarn-bridge:8032", 10020, 3600, "img", 600), null, null, null, null, null);
        StepVerifier.create(withoutPort.withinTenantLimits(new Tenant(), specs(8, 4096, 2))).expectNextCount(1).verifyComplete();
    }
}

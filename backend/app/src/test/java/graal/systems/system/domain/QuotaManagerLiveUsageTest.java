package graal.systems.system.domain;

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
import graal.systems.system.ResourceUsage;
import graal.systems.system.adapter.QuotaCurrentValueRepositoryAdapter;
import graal.systems.system.adapter.QuotaRepositoryAdapter;
import graal.systems.system.port.ResourceUsageInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuples;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SEC-12 (2026-10-06): {@code GET /quotas} returns, for {@code run.max.parallel}, {@code runs.cpu.max} and
 * {@code runs.memory.max}, the COMPUTED usage (running runs, running workspaces) and not the
 * {@code quota_current} counter, which nothing increments for them. The other keys keep their counter.
 */
class QuotaManagerLiveUsageTest {

    final QuotaRepositoryAdapter quotas = mock(QuotaRepositoryAdapter.class);
    final QuotaCurrentValueRepositoryAdapter counters = mock(QuotaCurrentValueRepositoryAdapter.class);
    final ResourceUsageInputPort usage = mock(ResourceUsageInputPort.class);
    final QuotaManager manager = new QuotaManager(this.quotas, this.counters, this.usage, new RunQuotaDefaults("8", "16"),
            mock(graal.systems.security.rbac.RbacService.class), mock(graal.systems.system.adapter.TenantRegistryAdapter.class));
    final Tenant tenant = tenant();

    @Test
    @DisplayName("the usage keys read current usage (vCPU and GiB rounded up), the counters remain")
    void liveKeysReadTheCurrentUsage() {
        when(this.quotas.findQuotas(any())).thenReturn(Flux.just(
                quota(Quotas.RUN_MAX_PARALLEL, 100), quota(Quotas.RUNS_CPU_MAX, 4),
                quota(Quotas.RUNS_MEMORY_MAX, 16), quota(Quotas.JOBS_MAX, 1000), quota(Quotas.JOB_CPU_MAX, 4)));
        when(this.counters.findCurrentValueForQuotas(any(), any())).thenReturn(Flux.just(
                Tuples.of(Quotas.JOBS_MAX, 3), Tuples.of(Quotas.RUNS_CPU_MAX, 99)));
        when(this.usage.currentUsage(any())).thenReturn(Mono.just(new ResourceUsage(2, 1, 2500, 3000)));

        Map<String, Integer> current = this.manager.findQuotasForTenantOrSkuOrDefault(this.tenant).collectList().block()
                .stream().collect(Collectors.toMap(Quota::getKey, Quota::getCurrent));

        assertThat(current).containsEntry(Quotas.RUN_MAX_PARALLEL, 2)
                .containsEntry(Quotas.RUNS_CPU_MAX, 3)      // 2.5 vCPU → 3, and not the stale counter (99)
                .containsEntry(Quotas.RUNS_MEMORY_MAX, 3)   // 3000 MiB → 3 GiB
                .containsEntry(Quotas.JOBS_MAX, 3)          // counter unchanged
                .containsEntry(Quotas.JOB_CPU_MAX, 0);      // bound of ONE run: no current value
    }

    @Test
    @DisplayName("D6: without a database row, runs.cpu.max and runs.memory.max still have their configured default, and their usage")
    void theRunDefaultsAlwaysApply() {
        when(this.quotas.findQuotas(any())).thenReturn(Flux.just(quota(Quotas.JOBS_MAX, 1000)));
        when(this.counters.findCurrentValueForQuotas(any(), any())).thenReturn(Flux.just(Tuples.of(Quotas.JOBS_MAX, 3)));
        when(this.usage.currentUsage(any())).thenReturn(Mono.just(new ResourceUsage(1, 1, 2000, 4096)));

        Map<String, Quota> result = this.manager.findQuotasForTenantOrSkuOrDefault(this.tenant).collectList().block()
                .stream().collect(Collectors.toMap(Quota::getKey, q -> q));

        assertThat(result.get(Quotas.JOBS_MAX).getCurrent()).isEqualTo(3);
        assertThat(result.get(Quotas.RUNS_CPU_MAX)).extracting(Quota::getLimit, Quota::getCurrent, Quota::getScope)
                .containsExactly(8, 2, "default");
        assertThat(result.get(Quotas.RUNS_MEMORY_MAX)).extracting(Quota::getLimit, Quota::getCurrent, Quota::getScope)
                .containsExactly(16, 4, "default");
    }

    @Test
    @DisplayName("without a usage key requested (another key), usage is not computed")
    void noLiveKeyNoUsageRead() {
        when(this.quotas.findQuotaByKey(any(), any())).thenReturn(Flux.just(quota(Quotas.JOBS_MAX, 1000)));
        when(this.counters.findCurrentValueForQuota(any(), any())).thenReturn(Mono.just(Tuples.of(Quotas.JOBS_MAX, 3)));

        Quota result = this.manager.findQuotaByKeyForTenantOrSkuOrDefault(this.tenant, Quotas.JOBS_MAX).block();

        assertThat(result.getCurrent()).isEqualTo(3);
        verify(this.usage, never()).currentUsage(any());
    }

    @Test
    @DisplayName("D6: the default row takes the configured default; a tenant row (set by the platform) takes precedence")
    void theTenantRowWinsOverTheConfiguredDefault() {
        Quota tenantRow = quota(Quotas.RUNS_MEMORY_MAX, 32);
        tenantRow.setScope("tenant");
        when(this.quotas.findQuotas(any())).thenReturn(Flux.just(quota(Quotas.RUNS_CPU_MAX, 4),
                quota(Quotas.RUNS_MEMORY_MAX, 16), tenantRow));

        Map<String, Integer> limits = this.manager.findQuotaLimitsForTenantOrSkuOrDefault(this.tenant).collectList().block()
                .stream().collect(Collectors.toMap(Quota::getKey, Quota::getLimit));

        assertThat(limits).containsEntry(Quotas.RUNS_CPU_MAX, 8)      // the row seeded at 4 follows the setting
                .containsEntry(Quotas.RUNS_MEMORY_MAX, 32);            // the tenant's override stays
    }

    @Test
    @DisplayName("the limits alone (check at launch) read neither counter nor usage")
    void limitsOnly() {
        when(this.quotas.findQuotas(any())).thenReturn(Flux.just(quota(Quotas.JOB_CPU_MAX, 4)));

        assertThat(this.manager.findQuotaLimitsForTenantOrSkuOrDefault(this.tenant).collectList().block())
                .extracting(Quota::getKey, Quota::getLimit)
                .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple(Quotas.JOB_CPU_MAX, 4),
                        org.assertj.core.groups.Tuple.tuple(Quotas.RUNS_CPU_MAX, 8),
                        org.assertj.core.groups.Tuple.tuple(Quotas.RUNS_MEMORY_MAX, 16),
                        // ADR 0105, H7: the caps of the YARN bridge stand in for the default row of the yarn.* keys.
                        org.assertj.core.groups.Tuple.tuple(Quotas.YARN_CONTAINERS_MAX, 8),
                        org.assertj.core.groups.Tuple.tuple(Quotas.YARN_CONTAINER_MEMORY_MAX, 4096),
                        org.assertj.core.groups.Tuple.tuple(Quotas.YARN_CONTAINER_VCORES_MAX, 2));
        verify(this.usage, never()).currentUsage(any());
        verify(this.counters, never()).findCurrentValueForQuotas(any(), any());
    }

    private static Quota quota(String key, int limit) {
        Quota quota = new Quota();
        quota.setId(key);
        quota.setKey(key);
        quota.setScope("default");
        quota.setLimit(limit);
        return quota;
    }

    private static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("t-usage");
        return tenant;
    }
}

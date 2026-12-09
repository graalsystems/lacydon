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
 * SEC-12 (2026-10-06) : {@code GET /quotas} rend, pour {@code run.max.parallel}, {@code runs.cpu.max} et
 * {@code runs.memory.max}, l'usage CALCULÉ (runs en cours, espaces en marche) et non le compteur
 * {@code quota_current}, que rien n'incrémente pour elles. Les autres clés gardent leur compteur.
 */
class QuotaManagerLiveUsageTest {

    final QuotaRepositoryAdapter quotas = mock(QuotaRepositoryAdapter.class);
    final QuotaCurrentValueRepositoryAdapter counters = mock(QuotaCurrentValueRepositoryAdapter.class);
    final ResourceUsageInputPort usage = mock(ResourceUsageInputPort.class);
    final QuotaManager manager = new QuotaManager(this.quotas, this.counters, this.usage, new RunQuotaDefaults("8", "16"),
            mock(graal.systems.security.rbac.RbacService.class), mock(graal.systems.system.adapter.TenantRegistryAdapter.class));
    final Tenant tenant = tenant();

    @Test
    @DisplayName("les clés d'usage lisent l'usage courant (vCPU et Gio arrondis au-dessus), les compteurs restent")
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
                .containsEntry(Quotas.RUNS_CPU_MAX, 3)      // 2,5 vCPU → 3, et pas le compteur périmé (99)
                .containsEntry(Quotas.RUNS_MEMORY_MAX, 3)   // 3000 Mio → 3 Gio
                .containsEntry(Quotas.JOBS_MAX, 3)          // compteur inchangé
                .containsEntry(Quotas.JOB_CPU_MAX, 0);      // borne d'UN run : pas de valeur courante
    }

    @Test
    @DisplayName("D6 : sans ligne en base, runs.cpu.max et runs.memory.max ont quand même leur défaut réglé, et leur usage")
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
    @DisplayName("sans clé d'usage demandée (une autre clé), l'usage n'est pas calculé")
    void noLiveKeyNoUsageRead() {
        when(this.quotas.findQuotaByKey(any(), any())).thenReturn(Flux.just(quota(Quotas.JOBS_MAX, 1000)));
        when(this.counters.findCurrentValueForQuota(any(), any())).thenReturn(Mono.just(Tuples.of(Quotas.JOBS_MAX, 3)));

        Quota result = this.manager.findQuotaByKeyForTenantOrSkuOrDefault(this.tenant, Quotas.JOBS_MAX).block();

        assertThat(result.getCurrent()).isEqualTo(3);
        verify(this.usage, never()).currentUsage(any());
    }

    @Test
    @DisplayName("D6 : la ligne default prend le défaut réglé ; une ligne tenant (posée par la plateforme) l'emporte")
    void theTenantRowWinsOverTheConfiguredDefault() {
        Quota tenantRow = quota(Quotas.RUNS_MEMORY_MAX, 32);
        tenantRow.setScope("tenant");
        when(this.quotas.findQuotas(any())).thenReturn(Flux.just(quota(Quotas.RUNS_CPU_MAX, 4),
                quota(Quotas.RUNS_MEMORY_MAX, 16), tenantRow));

        Map<String, Integer> limits = this.manager.findQuotaLimitsForTenantOrSkuOrDefault(this.tenant).collectList().block()
                .stream().collect(Collectors.toMap(Quota::getKey, Quota::getLimit));

        assertThat(limits).containsEntry(Quotas.RUNS_CPU_MAX, 8)      // la ligne seedée à 4 suit le réglage
                .containsEntry(Quotas.RUNS_MEMORY_MAX, 32);            // la surcharge du locataire reste
    }

    @Test
    @DisplayName("les limites seules (contrôle au lancement) ne lisent ni compteur ni usage")
    void limitsOnly() {
        when(this.quotas.findQuotas(any())).thenReturn(Flux.just(quota(Quotas.JOB_CPU_MAX, 4)));

        assertThat(this.manager.findQuotaLimitsForTenantOrSkuOrDefault(this.tenant).collectList().block())
                .extracting(Quota::getKey, Quota::getLimit)
                .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple(Quotas.JOB_CPU_MAX, 4),
                        org.assertj.core.groups.Tuple.tuple(Quotas.RUNS_CPU_MAX, 8),
                        org.assertj.core.groups.Tuple.tuple(Quotas.RUNS_MEMORY_MAX, 16),
                        // ADR 0105, H7 : les plafonds du pont YARN tiennent lieu de ligne default des clés yarn.*.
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

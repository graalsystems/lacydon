package graal.systems.system.domain;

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

import graal.systems.core.NothingWrittenException;
import graal.systems.core.Quotas;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Quota;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.ResourceUsage;
import graal.systems.system.adapter.QuotaCurrentValueRepositoryAdapter;
import graal.systems.system.adapter.QuotaRepositoryAdapter;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.ResourceUsageInputPort;
import graal.systems.core.Tenant;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuple4;
import reactor.util.function.Tuples;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

// search in this order: scope == tenant, scope == sku, scope == default
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class QuotaManager implements QuotaManagerInputPort {

    private final QuotaRepositoryAdapter quotaRepositoryAdapter;
    private final QuotaCurrentValueRepositoryAdapter quotaCurrentValueRepositoryAdapter;
    private final ResourceUsageInputPort resourceUsageInputPort;
    private final RunQuotaDefaults runQuotaDefaults;
    private final RbacService rbacService;
    private final TenantRegistryAdapter tenantRegistryAdapter;

    /**
     * Les clés dont la valeur courante est un USAGE, pas un compteur (SEC-12, 2026-10-06) : elle se
     * calcule à la lecture depuis les runs en cours et les espaces en marche ({@link ResourceUsageInputPort}),
     * jamais depuis {@code quota_current}, que rien n'incrémente pour elles. vCPU et Gio arrondis au-dessus
     * ({@code current} est un entier). {@code job.cpu.max} et {@code job.memory.max} bornent UN run :
     * pas de valeur courante, 0.
     */
    static final Set<String> LIVE_KEYS = Set.of(Quotas.RUN_MAX_PARALLEL, Quotas.RUNS_CPU_MAX, Quotas.RUNS_MEMORY_MAX);

    // boolean canUpdate, int max, int current, int plus
    @Override
    public Mono<Tuple4<Boolean, Integer, Integer, Integer>> canUpdateQuota(Tenant tenant, String key, Integer plusOrMinus) {
        return this.findQuotaByKeyForTenantOrSkuOrDefault(tenant, key)
                .map(quota ->
                        Tuples.of((quota.getCurrent() + plusOrMinus) <= quota.getLimit(), quota.getLimit(), quota.getCurrent(), plusOrMinus))
                .switchIfEmpty(Mono.defer(() -> quotaNotFound(tenant, key)));
    }

    private static Mono<Tuple4<Boolean, Integer, Integer, Integer>> quotaNotFound(Tenant tenant, String key) {
        log.warn("Quota {} not found for {}/{}", key, tenant.getName(), tenant.getId());
        return Mono.just(Tuples.of(false, 0, 0, 0));
    }

    @Override
    public Mono<Integer> incrementOrDecrementValueForQuota(Tenant tenant, String key, Integer plusOrMinus) {
        return this.filterForTenantOrSkuOrDefault(this.quotaRepositoryAdapter.findQuotaByKey(tenant, key), key::equals)
                .collectList()
                .flatMap(l -> l.isEmpty() ? Mono.empty() : Mono.just(l.get(0)))
                .flatMap(quota -> this.quotaCurrentValueRepositoryAdapter.incrementOrDecrementValueForQuota(tenant, quota, plusOrMinus).map(t2 -> t2.getT2()));
    }

    @Override
    public Flux<Quota> findQuotasForTenantOrSkuOrDefault(Tenant tenant) {
        return this.filterForTenantOrSkuOrDefault(this.quotaRepositoryAdapter.findQuotas(tenant))
                .collectList()
                .flatMapMany(quotas ->
                        this.quotaCurrentValueRepositoryAdapter.findCurrentValueForQuotas(tenant, quotas)
                                .collectList()
                                .flatMapMany(values -> {
                                    Map<String, Integer> collect = values.stream().collect(Collectors.toMap(Tuple2::getT1, Tuple2::getT2));
                                    quotas.forEach(q -> {
                                        Integer current = collect.getOrDefault(q.getKey(), 0);
                                        q.setCurrent(current);
                                    });
                                    return Flux.fromIterable(quotas);
                                })
                )
                .collectList()
                .flatMapMany(quotas -> withLiveUsage(tenant, quotas))
                ;
    }

    @Override
    public Flux<Quota> findQuotaLimitsForTenantOrSkuOrDefault(Tenant tenant) {
        return this.filterForTenantOrSkuOrDefault(this.quotaRepositoryAdapter.findQuotas(tenant));
    }

    /** Remplace {@code current} des {@link #LIVE_KEYS} par l'usage calculé ; une seule lecture d'usage. */
    private Flux<Quota> withLiveUsage(Tenant tenant, List<Quota> quotas) {
        if (quotas.stream().noneMatch(q -> LIVE_KEYS.contains(q.getKey()))) {
            return Flux.fromIterable(quotas);
        }
        return this.resourceUsageInputPort.currentUsage(tenant)
                .flatMapMany(usage -> {
                    quotas.forEach(q -> applyUsage(q, usage));
                    return Flux.fromIterable(quotas);
                });
    }

    static void applyUsage(Quota quota, ResourceUsage usage) {
        switch (quota.getKey()) {
            case Quotas.RUN_MAX_PARALLEL -> quota.setCurrent(usage.runs());
            case Quotas.RUNS_CPU_MAX -> quota.setCurrent((int) ((usage.milliCpus() + 999) / 1000));
            case Quotas.RUNS_MEMORY_MAX -> quota.setCurrent((int) ((usage.memoryMb() + 1023) / 1024));
            case null, default -> {
            }
        }
    }

    @Override
    public Mono<Quota> findQuotaByKeyForTenantOrSkuOrDefault(Tenant tenant, String key) {
        return this.filterForTenantOrSkuOrDefault(this.quotaRepositoryAdapter.findQuotaByKey(tenant, key), key::equals)
                .collectList()
                .flatMap(l -> l.isEmpty() ? Mono.empty() : Mono.just(l.get(0)))
                .flatMap(getCurrentValue(tenant));
    }

    @Override
    public Mono<Quota> findQuotaByIdForTenantOrSkuOrDefault(Tenant tenant, String id) {
        return this.quotaRepositoryAdapter.findQuotaById(tenant, id)
                .flatMap(getCurrentValue(tenant))
                .flatMap(quota -> withLiveUsage(tenant, List.of(quota)).next());
    }

    private Function<Quota, Mono<? extends Quota>> getCurrentValue(Tenant tenant) {
        return quota ->
                this.quotaCurrentValueRepositoryAdapter.findCurrentValueForQuota(tenant, quota)
                        .map(value -> {
                            quota.setCurrent(value.getT2());
                            return quota;
                        })
                        .switchIfEmpty(Mono.just(quota));
    }



    /**
     * Une ligne par clé : portée {@code tenant}, sinon {@code sku}, sinon {@code default}. Depuis D6 (2026-10-27), la
     * limite d'une ligne {@code default} de {@code runs.cpu.max} / {@code runs.memory.max} est celle du réglage
     * ({@link RunQuotaDefaults}), et le réglage tient lieu de ligne {@code default} absente : {@code wanted} dit quelles
     * clés réglées la lecture demande (toutes pour une liste, une seule pour une clé).
     */
    private Flux<Quota> filterForTenantOrSkuOrDefault(Flux<Quota> quotas, Predicate<String> wanted) {
        return quotas
                .groupBy(Quota::getKey)
                .flatMap(r -> r.collectMap(Quota::getScope))
                .map(r -> r.getOrDefault("tenant", r.getOrDefault("sku", r.get("default"))))
                .map(this.runQuotaDefaults::apply)
                .collectList()
                .flatMapMany(picked -> {
                    List<Quota> all = new ArrayList<>(picked);
                    Set<String> present = picked.stream().map(Quota::getKey).collect(Collectors.toSet());
                    this.runQuotaDefaults.limits().keySet().stream()
                            .filter(key -> !present.contains(key) && wanted.test(key))
                            .map(this.runQuotaDefaults::synthesize)
                            .forEach(all::add);
                    return Flux.fromIterable(all);
                });
    }

    private Flux<Quota> filterForTenantOrSkuOrDefault(Flux<Quota> quotas) {
        return filterForTenantOrSkuOrDefault(quotas, key -> true);
    }

    // --- administrateur de la PLATEFORME : le plafond d'un locataire (D6, 2026-10-27) ----------------------------------

    /**
     * Les quotas effectifs d'un AUTRE locataire, avec leur usage : ce que verrait {@code GET /quotas} de ce locataire.
     * Administrateur de la plateforme seul (403 {@code UNAUTHORIZED} avant toute lecture) ; locataire inconnu → 404
     * {@code TENANT_NOT_FOUND}.
     */
    @Override
    public Mono<List<Quota>> findQuotasOfTenant(String tenantId) {
        return platformOnly().then(Mono.defer(() -> target(tenantId)
                .flatMap(target -> findQuotasForTenantOrSkuOrDefault(target).collectList())));
    }

    /** Le locataire visé par l'administrateur de la plateforme ; absent → 404 {@code TENANT_NOT_FOUND}. */
    private Mono<Tenant> target(String tenantId) {
        return this.tenantRegistryAdapter.findTenantById(tenantId)
                .switchIfEmpty(Mono.error(() -> new NothingWrittenException(StandardErrorCodes.TENANT_NOT_FOUND.getError(tenantId))));
    }

    /**
     * Pose (ou remplace) la limite de portée {@code tenant} d'une clé pour un locataire. Le corps n'est lu qu'APRÈS le
     * contrôle de droit ({@code RightBeforeValidationTest}). La clé doit exister pour ce locataire (une ligne de portée
     * default, sku ou tenant, ou un défaut réglé) — sinon 404 {@code QUOTA_NOT_FOUND} ; la limite est un entier dans
     * [0, {@value #MAX_LIMIT}] — sinon 400 {@code QUOTA_INVALID}. Rend le quota effectif, usage compris.
     */
    @Override
    public Mono<Quota> setTenantQuota(String tenantId, String key, Mono<Object> limit) {
        return platformOnly().then(Mono.defer(() -> target(tenantId)
                .flatMap(target -> limit
                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.QUOTA_INVALID.wrapAsException("limit is mandatory")))
                        .map(QuotaManager::validLimit)
                        .flatMap(value -> this.findQuotaByKeyForTenantOrSkuOrDefault(target, key)
                                .switchIfEmpty(Mono.error(() -> new NothingWrittenException(StandardErrorCodes.QUOTA_NOT_FOUND.getError(key))))
                                .flatMap(current -> {
                                    Quota row = new Quota();
                                    row.setKey(key);
                                    row.setLevel(current.getLevel());
                                    row.setScope("tenant");
                                    row.setName(current.getName());
                                    row.setDescription(current.getDescription());
                                    row.setLimit(value);
                                    return this.quotaRepositoryAdapter.replaceTenantQuota(target, row);
                                })
                                .then(Mono.defer(() -> this.findQuotasForTenantOrSkuOrDefault(target)
                                        .filter(q -> key.equals(q.getKey())).next()))))));
    }

    /**
     * Retire la limite de portée {@code tenant} d'une clé : le locataire revient au défaut (sku, puis plateforme).
     * Le locataire n'en avait pas : 404 {@code QUOTA_NOT_FOUND} (rien n'a été écrit).
     */
    @Override
    public Mono<Void> deleteTenantQuota(String tenantId, String key) {
        return platformOnly().then(Mono.defer(() -> target(tenantId)
                .flatMap(target -> this.quotaRepositoryAdapter.deleteTenantQuota(target, key))
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.QUOTA_NOT_FOUND.getError(key)))));
    }

    /** Le plus grand plafond accepté : au-delà, une faute de frappe plutôt qu'une intention. */
    static final int MAX_LIMIT = 1_000_000;

    static int validLimit(Object raw) {
        if (raw instanceof Number number && !(raw instanceof Double) && !(raw instanceof Float)
                && new BigDecimal(number.toString()).stripTrailingZeros().scale() <= 0) {
            BigDecimal value = new BigDecimal(number.toString());
            if (value.signum() >= 0 && value.compareTo(BigDecimal.valueOf(MAX_LIMIT)) <= 0) {
                return value.intValueExact();
            }
        }
        throw StandardErrorCodes.QUOTA_INVALID.wrapAsException("limit must be an integer between 0 and " + MAX_LIMIT + ", got " + raw);
    }

    private Mono<Void> platformOnly() {
        return this.rbacService.isPlatformAdministrator()
                .flatMap(admin -> admin ? Mono.<Void>empty() : Mono.<Void>error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()));
    }
}

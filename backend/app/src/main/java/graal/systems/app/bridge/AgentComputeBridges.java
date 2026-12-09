package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AiException;
import graal.systems.ai.RunLaunch;
import graal.systems.ai.adapter.AgentComputeAdapter;
import graal.systems.ai.port.AgentComputeInputPort;
import graal.systems.billing.Constants;
import graal.systems.billing.port.PriceManagerInputPort;
import graal.systems.core.AuthenticationType;
import graal.systems.core.Error;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.ForbiddenException;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.InternalException;
import graal.systems.core.ProductType;
import graal.systems.core.Tenant;
import graal.systems.core.TooManyRequestsException;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.system.Job;
import graal.systems.system.RunActivity;
import graal.systems.system.RunInstanceType;
import graal.systems.system.adapter.InstanceTypePriceAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.RunLaunchGuardAdapter;
import graal.systems.system.domain.EventManager;
import graal.systems.system.domain.RunMetrics;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Le pont des garde-fous de CALCUL d'une politique d'agent (2026-12-05) : {@code system} y demande la permission de
 * lancer un run ({@link RunLaunchGuardAdapter}), {@code ai} y lit les runs récents du principal et la grille des
 * prix ({@link AgentComputeAdapter}).
 *
 * <h2>Qui est gouverné</h2>
 * <p>Un jeton machine ({@code CLIENT}) du locataire, sous le nom duquel les runs sont lancés
 * ({@code JobManager#checkClientOwner}) : il n'a de garde-fous que si sa politique en porte. Un utilisateur, un
 * appel interne, le planificateur n'ont pas de politique d'agent : ils passent comme avant. Les ports de {@code ai}
 * et de {@code billing} sont résolus à l'APPEL ({@link ObjectProvider}) : aucun cycle de construction avec
 * {@code JobManager}.</p>
 *
 * <h2>Le refus</h2>
 * <p>{@code AiException} 403 → {@link ForbiddenException} (403), 429 → {@link TooManyRequestsException} (429 et
 * {@code Retry-After}) : le code {@code AGENT_*} et le message nomment la borne. Gouvernance coupée par son drapeau :
 * le lancement passe comme avant.</p>
 */
@Configuration(proxyBeanMethods = false)
public class AgentComputeBridges {

    private final ObjectProvider<AgentComputeInputPort> guard;
    private final ObjectProvider<JobRepositoryAdapter> runs;
    private final ObjectProvider<PriceManagerInputPort> prices;

    public AgentComputeBridges(ObjectProvider<AgentComputeInputPort> guard, ObjectProvider<JobRepositoryAdapter> runs,
                               ObjectProvider<PriceManagerInputPort> prices) {
        this.guard = guard;
        this.runs = runs;
        this.prices = prices;
    }

    /** Les types d'instance de tous les pods du run, ceux du type choisi au lancement compris ; vide sans options. */
    static Map<String, Integer> instanceTypesOf(Job job) {
        if (job.getOptions() == null) {
            return Map.of();
        }
        try {
            Map<String, Integer> types = new HashMap<>(EventManager.getInstanceTypes(job));
            types.remove(null);
            return types;
        } catch (RuntimeException unreadable) {
            return Map.of();
        }
    }

    /** Le refus nommé de {@code ai}, tel que l'API le rend. */
    static InternalException refusal(AiException refusal) {
        Error error = new Error();
        error.setCode(refusal.code());
        error.setMessage(refusal.getMessage());
        if (refusal.status() == 429) {
            return new TooManyRequestsException(error, refusal.retryAfterSeconds() == null ? 60 : refusal.retryAfterSeconds().intValue());
        }
        return new ForbiddenException(error);
    }

    @Bean
    public RunLaunchGuardAdapter agentRunLaunchGuardBridge() {
        return (tenant, job, run) -> ReactiveSecurityContextHolder.getContext()
                .map(context -> Optional.ofNullable(context.getAuthentication()))
                .defaultIfEmpty(Optional.empty())
                .flatMap(authentication -> {
                    AgentComputeInputPort port = this.guard.getIfAvailable();
                    if (port == null || authentication.isEmpty() || !(authentication.get() instanceof InternalAuthentication caller)
                            || !AuthenticationType.CLIENT.equals(caller.getType())) {
                        return Mono.<Long>empty();
                    }
                    String principal = AbstractRbacService.principalIdOf(caller);
                    if (principal == null) {
                        return Mono.<Long>empty();
                    }
                    RunLaunch launch = new RunLaunch(tenant.getId(), principal, job.getId(), job.getProjectId(), RunMetrics.type(job),
                            instanceTypesOf(job), job.isContinuous(), job.getTimeoutSeconds());
                    return port.authorize(launch)
                            .flatMap(verdict -> verdict.timeoutSeconds() == null ? Mono.<Long>empty() : Mono.just(verdict.timeoutSeconds()))
                            .onErrorMap(AiException.class, AgentComputeBridges::refusal)
                            .onErrorResume(FeatureDisabledException.class, e -> Mono.empty());
                });
    }

    /**
     * Le prix à la minute que {@code GET /instance-types} publie (issue tranibor-agents#104) : la grille du
     * garde-fou lui-même ({@link AgentComputeInputPort#prices}), jamais un second calcul. Sans le port de {@code ai} :
     * aucun prix, le catalogue se rend comme avant.
     */
    @Bean
    public InstanceTypePriceAdapter instanceTypePriceBridge() {
        return tenant -> {
            AgentComputeInputPort port = this.guard.getIfAvailable();
            if (port == null || tenant == null || tenant.getId() == null) {
                return Mono.empty();
            }
            return port.prices(tenant.getId())
                    .map(prices -> new InstanceTypePriceAdapter.Prices(prices.perInstanceMinute(), prices.currency()));
        };
    }

    @Bean
    public AgentComputeAdapter agentComputeBridge() {
        return new AgentComputeAdapter() {
            @Override
            public Flux<RecentRun> recentRuns(String tenantId, String principalId, Instant since) {
                Tenant tenant = new Tenant();
                tenant.setId(tenantId);
                Instant now = Instant.now();
                return AgentComputeBridges.this.runs.getObject().findRunsByOwnerSince(tenant, principalId, since).map(runWithJob -> {
                    graal.systems.system.JobRun run = runWithJob.getRun();
                    Job job = RunInstanceType.applyTo(runWithJob.getJob(), run);
                    return new RecentRun(run.getId(), run.getCreated(), run.getStartedAt(), run.getUpdated(),
                            RunActivity.occupies(run, job, now), !RunActivity.isActive(run.getStatus()), instanceTypesOf(job),
                            job.getTimeoutSeconds());
                });
            }

            @Override
            public Mono<Void> serializeLaunches(String tenantId) {
                Tenant tenant = new Tenant();
                tenant.setId(tenantId);
                return Mono.defer(() -> AgentComputeBridges.this.runs.getObject().lockRunLaunches(tenant));
            }

            @Override
            public Mono<Prices> prices(String tenantId) {
                Tenant tenant = new Tenant();
                tenant.setId(tenantId);
                return Mono.defer(() -> AgentComputeBridges.this.prices.getObject().findPrices(tenant)
                        .filter(price -> ProductType.INSTANCE.equals(price.getProductType()) && price.getProductReference() != null
                                && price.getAmount() != null)
                        .collectList()
                        .map(list -> {
                            Map<String, BigDecimal> perMinute = new HashMap<>();
                            String currency = Constants.DEFAULT_CURRENCY;
                            for (graal.systems.billing.Price price : list) {
                                // La grille est MENSUELLE, facturée à la minute (CostManager) : prix ÷ minutes du mois.
                                perMinute.put(price.getProductReference(), price.getAmount().getNumber().numberValueExact(BigDecimal.class)
                                        .divide(BigDecimal.valueOf(Constants.MINUTES_IN_MONTH), 10, RoundingMode.HALF_UP));
                                currency = price.getAmount().getCurrency().getCurrencyCode();
                            }
                            return new Prices(perMinute, currency);
                        }));
            }
        };
    }
}

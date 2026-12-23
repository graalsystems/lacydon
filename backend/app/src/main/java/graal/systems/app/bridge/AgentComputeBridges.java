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
 * The bridge of the COMPUTE guardrails of an agent policy (2026-12-05): {@code system} asks it for permission to
 * launch a run ({@link RunLaunchGuardAdapter}), {@code ai} reads through it the principal's recent runs and the
 * price grid ({@link AgentComputeAdapter}).
 *
 * <h2>Who is governed</h2>
 * <p>A machine token ({@code CLIENT}) of the tenant, under whose name the runs are launched
 * ({@code JobManager#checkClientOwner}): it only has guardrails if its policy carries some. A user, an
 * internal call, the scheduler have no agent policy: they go through as before. The ports of {@code ai}
 * and {@code billing} are resolved at CALL time ({@link ObjectProvider}): no construction cycle with
 * {@code JobManager}.</p>
 *
 * <h2>The refusal</h2>
 * <p>{@code AiException} 403 → {@link ForbiddenException} (403), 429 → {@link TooManyRequestsException} (429 and
 * {@code Retry-After}): the {@code AGENT_*} code and the message name the limit. Governance switched off by its
 * flag: the launch goes through as before.</p>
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

    /** The instance types of all the pods of the run, the type chosen at launch included; empty without options. */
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

    /** The explicit refusal from {@code ai}, as the API returns it. */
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
     * The per-minute price that {@code GET /instance-types} publishes (issue tranibor-agents#104): the grid of the
     * guardrail itself ({@link AgentComputeInputPort#prices}), never a second computation. Without the {@code ai}
     * port: no price, the catalog is returned as before.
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
                                // The grid is MONTHLY, billed by the minute (CostManager): price ÷ minutes of the month.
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

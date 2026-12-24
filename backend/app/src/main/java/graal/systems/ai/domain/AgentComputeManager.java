package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AgentDenialTrail;
import graal.systems.ai.AgentPolicy;
import graal.systems.ai.AiException;
import graal.systems.ai.ComputeLimits;
import graal.systems.ai.RunLaunch;
import graal.systems.ai.RunLaunchVerdict;
import graal.systems.ai.adapter.AgentComputeAdapter;
import graal.systems.ai.adapter.AgentRepositoryAdapter;
import graal.systems.ai.port.AgentComputeInputPort;
import graal.systems.security.audit.AuditTrail;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.TreeSet;

/**
 * The COMPUTE guardrails of an agent policy, judged when a run is launched (2026-12-05, compute delegated by an
 * external agent). {@link AgentGovernanceManager} says what the agent may CALL; this one says what it may have
 * LAUNCHED: a policy that bounded operations but not instance types let {@code run_job} request
 * any size.
 *
 * <h2>In this order, at the first refusal</h2>
 * <ol>
 *   <li><strong>job type</strong> outside the list: 403 {@code AGENT_JOB_TYPE_NOT_ALLOWED};</li>
 *   <li><strong>instance type</strong> outside the list, for any one of the pods of the run: 403
 *       {@code AGENT_INSTANCE_TYPE_NOT_ALLOWED};</li>
 *   <li><strong>maximum duration</strong>: never a refusal for a job that is too long, but its deadline is
 *       BROUGHT DOWN to the limit and the scheduler cuts the run off beyond it ({@code activeDeadlineSeconds}).
 *       A continuous job has no deadline: 403 {@code AGENT_RUN_DURATION_UNENFORCEABLE};</li>
 *   <li><strong>estimated maximum spend of a run</strong> (grid price × deadline): 403
 *       {@code AGENT_RUN_COST_EXCEEDED}; without a deadline or without a price for an instance type, the spend
 *       cannot be bounded and the launch is refused ({@code AGENT_RUN_COST_UNBOUNDED},
 *       {@code AGENT_RUN_COST_UNKNOWN}) — never accepted "at zero";</li>
 *   <li><strong>concurrent runs</strong>: 429 {@code AGENT_CONCURRENT_RUNS_EXCEEDED}; <strong>spend of the
 *       day</strong>: 429 {@code AGENT_DAILY_COST_EXCEEDED}, with {@code Retry-After}. The tenant's launches are
 *       serialized before counting: two simultaneous launches do not both take the last slot.</li>
 * </ol>
 *
 * <h2>The spend is an ESTIMATE</h2>
 * <p>The platform's cost model (F8.12, {@code CostManager}) bills MEASURED usage: instance minutes ×
 * monthly grid price ÷ 43,200. Nothing is measured before a launch: the cap of a run bounds the WORST case
 * (the run goes to its deadline), the daily one adds up the real cost of finished runs (start → end) and the
 * worst case of runs in progress. A lower actual spend is never wrongly refused; a missing price grid
 * refuses, it opens nothing.</p>
 *
 * <p>The refusal is an explicit {@link AiException} (the {@code app} bridge returns it as a 403/429 of the API),
 * noted in the agent's call feed ({@link AgentDenialTrail}) and in the audit log ({@link AuditTrail}).</p>
 */
@Slf4j
@Service
public class AgentComputeManager implements AgentComputeInputPort {

    /** The rolling 24 h of the daily cap. */
    static final Duration DAY = Duration.ofHours(24);

    private final AgentRepositoryAdapter repository;
    private final AgentComputeAdapter compute;
    private Clock clock = Clock.systemUTC();

    public AgentComputeManager(AgentRepositoryAdapter repository, AgentComputeAdapter compute) {
        this.repository = repository;
        this.compute = compute;
    }

    void clock(Clock clock) {
        this.clock = clock;
    }

    @Override
    public Mono<RunLaunchVerdict> authorize(RunLaunch launch) {
        if (launch.principalId() == null || launch.tenantId() == null) {
            return Mono.just(RunLaunchVerdict.UNRESTRICTED);
        }
        return this.repository.findPolicyByPrincipal(launch.tenantId(), launch.principalId())
                .filter(policy -> policy.computeLimits() != null && policy.revoked() == null)
                .flatMap(policy -> authorize(launch, policy, policy.computeLimits()))
                .defaultIfEmpty(RunLaunchVerdict.UNRESTRICTED);
    }

    /** The estimation grid, the one {@link #authorize(RunLaunch)} reads (and {@code GET /instance-types} publishes). */
    @Override
    public Mono<AgentComputeAdapter.Prices> prices(String tenantId) {
        return this.compute.prices(tenantId);
    }

    private Mono<RunLaunchVerdict> refuse(AiException refusal) {
        return AgentDenialTrail.note(refusal.code(), refusal.getMessage(), refusal.status())
                .then(AuditTrail.markRefused())
                .then(Mono.error(refusal));
    }

    private Mono<RunLaunchVerdict> authorize(RunLaunch launch, AgentPolicy policy, ComputeLimits limits) {
        if (limits.allowedJobTypes() != null && !AgentGovernanceManager.matches(limits.allowedJobTypes(), launch.jobType())) {
            return refuse(AiException.forbidden("AGENT_JOB_TYPE_NOT_ALLOWED", "The policy of this agent does not allow job type "
                    + launch.jobType() + " (allowed: " + limits.allowedJobTypes() + ")"));
        }
        if (limits.allowedInstanceTypes() != null) {
            for (String type : new TreeSet<>(launch.instanceTypes().keySet().stream().filter(t -> t != null).toList())) {
                if (!AgentGovernanceManager.matches(limits.allowedInstanceTypes(), type)) {
                    return refuse(AiException.forbidden("AGENT_INSTANCE_TYPE_NOT_ALLOWED", "The policy of this agent does not allow instance type "
                            + type + " (allowed: " + limits.allowedInstanceTypes() + ")"));
                }
            }
        }
        // The imposed deadline: the shorter of the job's and the limit.
        Long deadline = launch.timeoutSeconds();
        Long imposed = null;
        if (limits.maxRunDurationSeconds() != null) {
            if (launch.continuous()) {
                return refuse(AiException.forbidden("AGENT_RUN_DURATION_UNENFORCEABLE", "The policy of this agent caps a run at "
                        + limits.maxRunDurationSeconds() + " s, and a continuous job has no deadline to cap"));
            }
            if (deadline == null || deadline > limits.maxRunDurationSeconds()) {
                imposed = limits.maxRunDurationSeconds();
                deadline = imposed;
            }
        }
        RunLaunchVerdict verdict = new RunLaunchVerdict(imposed);
        if (!limits.costBounded() && !limits.countsRuns()) {
            return Mono.just(verdict);
        }
        if (limits.costBounded() && (launch.continuous() || deadline == null)) {
            return refuse(AiException.forbidden("AGENT_RUN_COST_UNBOUNDED", "The policy of this agent caps the estimated cost of a run, "
                    + "and this run has no deadline to bound it"));
        }
        Long bound = deadline;
        return prices(launch.tenantId()).flatMap(prices -> {
            BigDecimal cost = BigDecimal.ZERO;
            if (limits.costBounded()) {
                BigDecimal unit = unitCost(launch.instanceTypes(), prices.perInstanceMinute());
                if (unit == null) {
                    return refuse(AiException.forbidden("AGENT_RUN_COST_UNKNOWN", "The policy of this agent caps the estimated cost, and the price grid "
                            + "has no price for instance type(s) " + unpriced(launch.instanceTypes(), prices.perInstanceMinute())));
                }
                cost = unit.multiply(BigDecimal.valueOf(minutes(bound)));
                if (limits.maxRunCost() != null && cost.compareTo(limits.maxRunCost()) > 0) {
                    return refuse(AiException.forbidden("AGENT_RUN_COST_EXCEEDED", "The policy of this agent caps a run at " + limits.maxRunCost()
                            + " " + prices.currency() + "; this run could cost up to " + money(cost) + " " + prices.currency() + " (" + bound + " s deadline)"));
                }
            }
            if (!limits.countsRuns()) {
                return Mono.just(verdict);
            }
            BigDecimal thisRun = cost;
            Instant now = this.clock.instant();
            return this.compute.serializeLaunches(launch.tenantId())
                    .then(this.compute.recentRuns(launch.tenantId(), launch.principalId(), now.minus(DAY)).collectList())
                    .flatMap(runs -> {
                        long occupying = runs.stream().filter(AgentComputeAdapter.RecentRun::occupying).count();
                        if (limits.maxConcurrentRuns() != null && occupying >= limits.maxConcurrentRuns()) {
                            return refuse(AiException.tooManyRequests("AGENT_CONCURRENT_RUNS_EXCEEDED", "This agent already has " + occupying
                                    + " run(s) in progress; its policy allows " + limits.maxConcurrentRuns() + " at a time", 60));
                        }
                        if (limits.maxDailyCost() != null) {
                            BigDecimal spent = BigDecimal.ZERO;
                            for (AgentComputeAdapter.RecentRun run : runs) {
                                BigDecimal unit = unitCost(run.instanceTypes(), prices.perInstanceMinute());
                                spent = spent.add(unit == null ? BigDecimal.ZERO : unit.multiply(BigDecimal.valueOf(runMinutes(run))));
                            }
                            if (spent.add(thisRun).compareTo(limits.maxDailyCost()) > 0) {
                                return refuse(AiException.tooManyRequests("AGENT_DAILY_COST_EXCEEDED", "The policy of this agent caps the estimated "
                                        + "spend at " + limits.maxDailyCost() + " " + prices.currency() + " per 24 hours; " + money(spent) + " already estimated, "
                                        + "this run could add up to " + money(thisRun), 3600));
                            }
                        }
                        return Mono.just(verdict);
                    });
        });
    }

    /** The billed minutes: rounded up, like {@code EventManager#computeUsageForDuration}. */
    static long minutes(long seconds) {
        return (long) Math.ceil(Math.abs((double) seconds) / 60);
    }

    /** A finished run counts its billed duration (start → end); one in progress, or with no known end, its deadline. */
    static long runMinutes(AgentComputeAdapter.RecentRun run) {
        if (run.finished()) {
            return run.started() == null || run.updated() == null || !run.updated().isAfter(run.started()) ? 0
                    : minutes(Duration.between(run.started(), run.updated()).toSeconds());
        }
        return run.timeoutSeconds() == null ? 0 : minutes(run.timeoutSeconds());
    }

    /** The price of ONE minute of all the pods of the run; {@code null} if an instance type has no price. */
    static BigDecimal unitCost(Map<String, Integer> instanceTypes, Map<String, BigDecimal> prices) {
        BigDecimal total = BigDecimal.ZERO;
        for (Map.Entry<String, Integer> pod : instanceTypes.entrySet()) {
            if (pod.getKey() == null) {
                continue;
            }
            BigDecimal price = prices.get(pod.getKey());
            if (price == null) {
                return null;
            }
            total = total.add(price.multiply(BigDecimal.valueOf(pod.getValue() == null ? 1 : pod.getValue())));
        }
        return total;
    }

    static String unpriced(Map<String, Integer> instanceTypes, Map<String, BigDecimal> prices) {
        return new TreeSet<>(instanceTypes.keySet().stream().filter(t -> t != null && !prices.containsKey(t)).toList()).toString();
    }

    static String money(BigDecimal amount) {
        return amount.setScale(4, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }
}

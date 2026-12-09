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
 * Les garde-fous de CALCUL d'une politique d'agent, jugés au lancement d'un run (2026-12-05, calcul délégué par un
 * agent externe). {@link AgentGovernanceManager} dit ce que l'agent peut APPELER ; celui-ci dit ce qu'il peut faire
 * LANCER : une politique qui borne les opérations mais pas les types d'instance laissait {@code run_job} demander
 * n'importe quelle taille.
 *
 * <h2>Dans cet ordre, au premier refus</h2>
 * <ol>
 *   <li><strong>type de job</strong> hors de la liste : 403 {@code AGENT_JOB_TYPE_NOT_ALLOWED} ;</li>
 *   <li><strong>type d'instance</strong> hors de la liste, pour l'un quelconque des pods du run : 403
 *       {@code AGENT_INSTANCE_TYPE_NOT_ALLOWED} ;</li>
 *   <li><strong>durée maximale</strong> : jamais un refus pour un job trop long, mais son échéance est RAMENÉE à la
 *       borne et l'ordonnanceur coupe le run au-delà ({@code activeDeadlineSeconds}). Un job continu n'a pas
 *       d'échéance : 403 {@code AGENT_RUN_DURATION_UNENFORCEABLE} ;</li>
 *   <li><strong>dépense maximale estimée d'un run</strong> (prix de la grille × échéance) : 403
 *       {@code AGENT_RUN_COST_EXCEEDED} ; sans échéance ou sans prix pour un type d'instance, la dépense n'est pas
 *       bornable et le lancement est refusé ({@code AGENT_RUN_COST_UNBOUNDED}, {@code AGENT_RUN_COST_UNKNOWN}) —
 *       jamais accepté « à zéro » ;</li>
 *   <li><strong>runs simultanés</strong> : 429 {@code AGENT_CONCURRENT_RUNS_EXCEEDED} ; <strong>dépense du jour</strong> :
 *       429 {@code AGENT_DAILY_COST_EXCEEDED}, avec {@code Retry-After}. Les lancements du locataire sont sérialisés
 *       avant de compter : deux lancements simultanés ne prennent pas ensemble le dernier créneau.</li>
 * </ol>
 *
 * <h2>La dépense est une ESTIMATION</h2>
 * <p>Le modèle de coût de la plateforme (F8.12, {@code CostManager}) facture l'usage MESURÉ : minutes d'instance ×
 * prix mensuel de la grille ÷ 43 200. On ne mesure rien avant un lancement : le plafond d'un run borne le PIRE cas
 * (le run va jusqu'à son échéance), celui du jour additionne le coût réel des runs finis (démarrage → fin) et le pire
 * cas des runs en cours. Une dépense effective plus basse n'est jamais refusée à tort ; une grille de prix absente
 * refuse, elle n'ouvre rien.</p>
 *
 * <p>Le refus est une {@link AiException} nommée (le pont d'{@code app} la rend en 403/429 de l'API), noté dans le
 * fil des appels de l'agent ({@link AgentDenialTrail}) et dans le journal d'audit ({@link AuditTrail}).</p>
 */
@Slf4j
@Service
public class AgentComputeManager implements AgentComputeInputPort {

    /** Les 24 h glissantes du plafond du jour. */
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

    /** La grille de l'estimation, celle-là même que {@link #authorize(RunLaunch)} lit (et que {@code GET /instance-types} publie). */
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
        // L'échéance imposée : la plus courte du job et de la borne.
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

    /** Les minutes facturées : arrondies au-dessus, comme {@code EventManager#computeUsageForDuration}. */
    static long minutes(long seconds) {
        return (long) Math.ceil(Math.abs((double) seconds) / 60);
    }

    /** Un run fini compte sa durée facturée (démarrage → fin) ; un run en cours, ou sans fin connue, son échéance. */
    static long runMinutes(AgentComputeAdapter.RecentRun run) {
        if (run.finished()) {
            return run.started() == null || run.updated() == null || !run.updated().isAfter(run.started()) ? 0
                    : minutes(Duration.between(run.started(), run.updated()).toSeconds());
        }
        return run.timeoutSeconds() == null ? 0 : minutes(run.timeoutSeconds());
    }

    /** Le prix d'UNE minute de tous les pods du run ; {@code null} si un type d'instance n'a pas de prix. */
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

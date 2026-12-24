package graal.systems.ai;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.math.BigDecimal;
import java.util.List;

/**
 * The COMPUTE guardrails of an agent policy (2026-12-05, delegated compute): what the principal can have
 * launched, at what size, for how long, how many at once, for what estimated spend. Everything is optional,
 * an absent ({@code null}) field bounds nothing: an earlier policy behaves as before.
 *
 * <p>Applied when a run is LAUNCHED ({@code AgentComputeManager}), by graal-api, whatever the client (MCP
 * server, direct REST).</p>
 *
 * @param allowedInstanceTypes allowed instance types (patterns with {@code *}, like operations); {@code null} =
 *                             all. Applies to ALL the pods of the run (driver, executors, workers). An empty
 *                             list allows none
 * @param allowedJobTypes      allowed job types ({@code bash}, {@code spark}, {@code ray}…, patterns with
 *                             {@code *}); {@code null} = all
 * @param maxRunDurationSeconds maximum duration of a run: beyond it, the run is cut off by the scheduler
 *                             ({@code activeDeadlineSeconds}); the job's timeout is brought down to this limit.
 *                             A continuous job (without a deadline) is refused as long as it is set
 * @param maxConcurrentRuns    runs of THIS principal in progress at the same time (including the new one)
 * @param maxRunCost           cap on the estimated MAXIMUM spend of ONE run: instance price grid rate ×
 *                             run deadline. An estimate, never a measurement
 * @param maxDailyCost         cap on the estimated spend of THIS principal over a rolling 24 h: finished runs at
 *                             their billed duration, runs in progress at their deadline, plus the new run at its
 *                             own
 */
public record ComputeLimits(List<String> allowedInstanceTypes, List<String> allowedJobTypes, Long maxRunDurationSeconds,
                            Integer maxConcurrentRuns, BigDecimal maxRunCost, BigDecimal maxDailyCost) {

    /** Is a spend cap set? (it requires a known deadline and price) */
    public boolean costBounded() {
        return this.maxRunCost != null || this.maxDailyCost != null;
    }

    /** Must the principal's runs be counted (and therefore launches be serialized)? */
    public boolean countsRuns() {
        return this.maxConcurrentRuns != null || this.maxDailyCost != null;
    }
}

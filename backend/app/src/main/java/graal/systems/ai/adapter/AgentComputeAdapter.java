package graal.systems.ai.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

/**
 * What the compute guardrails of an agent policy read from {@code system} (runs) and {@code billing} (price
 * grid): an {@code app} bridge, the {@code ai} context depends on no other.
 */
public interface AgentComputeAdapter {

    /**
     * The runs launched by {@code principalId} (owner of the run) since {@code since}, most recent first.
     *
     * @param occupying  does the run still occupy resources (active status, within its deadline)?
     * @param finished   is the run finished? (otherwise it counts at its deadline)
     * @param started    the actual start; {@code null} if it never started
     * @param updated    the last write of the run: its end for a finished run
     * @param instanceTypes the instance types of its pods and their number
     */
    record RecentRun(String runId, Instant created, Instant started, Instant updated, boolean occupying, boolean finished,
                     Map<String, Integer> instanceTypes, Long timeoutSeconds) {
    }

    Flux<RecentRun> recentRuns(String tenantId, String principalId, Instant since);

    /**
     * Serializes the tenant's launches until the end of the current transaction: two simultaneous launches do
     * not both take the last slot ({@code lockRunLaunches}).
     */
    Mono<Void> serializeLaunches(String tenantId);

    /** The price of ONE minute of ONE instance of each priced instance type ({@code INSTANCE} grid), and the currency. */
    Mono<Prices> prices(String tenantId);

    record Prices(Map<String, BigDecimal> perInstanceMinute, String currency) {
    }
}

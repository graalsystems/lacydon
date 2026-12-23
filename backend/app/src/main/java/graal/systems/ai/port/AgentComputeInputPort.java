package graal.systems.ai.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.RunLaunch;
import graal.systems.ai.RunLaunchVerdict;
import graal.systems.ai.adapter.AgentComputeAdapter;
import reactor.core.publisher.Mono;

/**
 * The compute guardrails of an agent policy, judged when a run is launched (2026-12-05). Called by the
 * {@code app} bridge from {@code JobManager}, within the launch transaction.
 */
public interface AgentComputeInputPort {

    /**
     * Allows the launch, or refuses with an explicit {@code AiException} (403 {@code AGENT_*}: policy
     * limit; 429: too many runs in progress, daily spend reached). A principal without a policy, or without
     * compute guardrails, is not bounded.
     */
    Mono<RunLaunchVerdict> authorize(RunLaunch launch);

    /**
     * The price grid on which {@link #authorize(RunLaunch)} estimates the spend of a run: the price of ONE minute
     * of ONE instance of each priced type, excluding tax, and the currency. Published by {@code GET /instance-types}
     * ({@code price_per_minute}, issue #104 of tranibor-agents) so that the agent computes its worst case on THE
     * SAME figures as the guardrail.
     */
    Mono<AgentComputeAdapter.Prices> prices(String tenantId);
}

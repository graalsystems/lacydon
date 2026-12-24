package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.util.Map;

/**
 * The per-minute price of instance types, as an agent's spending guardrail estimates it (issue #104 of
 * tranibor-agents, 2026-12-08). A bridge from {@code app} to {@code ai}: {@code system} does not compute a
 * price of its own, it reads THAT of the guardrail ({@code AgentComputeInputPort#prices}), so that the agent
 * and the guardrail can never diverge.
 */
public interface InstanceTypePriceAdapter {

    /** The price of ONE minute of ONE instance of each priced type, excluding tax, and the currency of the grid. */
    Mono<Prices> prices(Tenant tenant);

    /**
     * @param perInstanceMinute by instance type id; an absent type has no price
     * @param currency          the currency (ISO 4217) of the grid
     */
    record Prices(Map<String, BigDecimal> perInstanceMinute, String currency) {
    }
}

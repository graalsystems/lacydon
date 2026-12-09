package graal.systems.system.adapter;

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

import graal.systems.core.FirewallRule;
import reactor.core.publisher.Flux;

public interface FirewallRegistryAdapter {

    Flux<FirewallRule> findFirewallRules(String tenantId);

}

package graal.systems.firewall.port;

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
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface FirewallRuleManagerInputPort {

    Flux<FirewallRule> findFirewallRules(Tenant tenant);

    Mono<FirewallRule> findFirewallRuleById(Tenant tenant, String id);

    Mono<FirewallRule> createFirewallRule(Tenant tenant, FirewallRule secret);

    Mono<FirewallRule> deleteFirewallRuleById(Tenant tenant, String id);

    Mono<FirewallRule> updateFirewallRule(Tenant tenant, FirewallRule oldFirewallRule, FirewallRule newFirewallRule);
}

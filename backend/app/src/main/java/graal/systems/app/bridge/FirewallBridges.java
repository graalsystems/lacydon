package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FirewallRule;
import graal.systems.firewall.StandardErrorCodes;
import graal.systems.firewall.port.FirewallRuleManagerInputPort;
import graal.systems.firewall.port.TenantManagerInputPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The bridge to the <strong>firewall</strong> domain: a tenant's access rules, read by
 * {@code system} when it exposes a job, a stream or a warehouse.
 *
 * <h2>What is replaced</h2>
 * <p>{@code system/extensions/remote-firewall}: 1 adapter, 1 method, to
 * {@code GET /firewall/rules} of the same process.</p>
 *
 * <h2>Same semantics as the HTTP call</h2>
 * <ul>
 *   <li><strong>Identity</strong>: that of the internal token ({@link InternalCall});</li>
 *   <li><strong>Tenant</strong>: the port only receives an identifier; it is resolved by firewall's
 *       {@link TenantManagerInputPort}, as the {@code X-Tenant} header was, and
 *       {@code TENANT_NOT_FOUND} if unknown.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class FirewallBridges {

    private final InternalCall internalCall;
    private final TenantManagerInputPort tenants;
    private final FirewallRuleManagerInputPort rules;

    public FirewallBridges(InternalCall internalCall, TenantManagerInputPort tenants, FirewallRuleManagerInputPort rules) {
        this.internalCall = internalCall;
        this.tenants = tenants;
        this.rules = rules;
    }

    /** {@code GET /firewall/rules}. */
    Flux<FirewallRule> findFirewallRules(String tenantId) {
        return this.internalCall.as(tenantId, this.tenants.findTenantById(tenantId)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.TENANT_NOT_FOUND.wrapAsException(tenantId)))
                .flatMapMany(this.rules::findFirewallRules));
    }

    @Bean
    public graal.systems.system.adapter.FirewallRegistryAdapter systemFirewallRegistryBridge() {
        return FirewallBridges.this::findFirewallRules;
    }
}

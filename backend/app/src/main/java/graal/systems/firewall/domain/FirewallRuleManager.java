package graal.systems.firewall.domain;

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
import graal.systems.firewall.adapter.FirewallRuleRepositoryAdapter;
import graal.systems.firewall.port.FirewallRuleManagerInputPort;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class FirewallRuleManager implements FirewallRuleManagerInputPort {

    private final FirewallRuleRepositoryAdapter firewallRuleRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final graal.systems.security.rbac.RbacService rbacService;

    @Override
    public Flux<FirewallRule> findFirewallRules(Tenant tenant) {
        // Reading reserved to /tenant/admin (2026-10-05, ReadsRequireAPermissionTest): a member with NO assignment
        // could read the tenant's firewall rules.
        // The job, stream and warehouse managers read them through the bridge (InternalCall, platform): granted.
        return asTenantAdministrator(tenant, Mono.defer(() -> this.firewallRuleRepositoryAdapter.findFirewallRules(tenant).collectList())).flatMapMany(Flux::fromIterable);
    }

    @Override
    public Mono<FirewallRule> findFirewallRuleById(Tenant tenant, String id) {
        return asTenantAdministrator(tenant, Mono.defer(() -> this.firewallRuleRepositoryAdapter.findFirewallRuleById(tenant, id)));
    }

    @Override
    public Mono<FirewallRule> createFirewallRule(Tenant tenant, FirewallRule rule) {
        return asTenantAdministrator(tenant, Mono.defer(() -> {
            // Validated AFTER the permission check (RightBeforeValidationTest): a 400 tells nothing without /tenant/admin.
            FirewallRuleValidation.validate(rule);
            // `description` is NOT NULL in the database and optional in the contract (and in the console form).
            if (rule.getDescription() == null) {
                rule.setDescription("");
            }
            Instant now = this.instantFactory.now();
            rule.setUpdated(now);
            rule.setCreated(now);
            if(rule.getId()==null)
                return this.firewallRuleRepositoryAdapter.createFirewallRule(tenant, rule);
            else
                return this.firewallRuleRepositoryAdapter.updateFirewallRule(tenant, rule);
        }));
    }

    @Override
    public Mono<FirewallRule> deleteFirewallRuleById(Tenant tenant, String id) {
        return asTenantAdministrator(tenant, Mono.defer(() -> {
            return this.firewallRuleRepositoryAdapter.findFirewallRuleById(tenant, id)
                    .flatMap(r ->
                            this.firewallRuleRepositoryAdapter.deleteFirewallRule(tenant, r)
                                    .thenReturn(r)
                    );
        }));
    }

    @Override
    public Mono<FirewallRule> updateFirewallRule(Tenant tenant, FirewallRule oldFirewallRule, FirewallRule newFirewallRule) {
        return asTenantAdministrator(tenant, Mono.defer(() -> {
            // The PATCHED rule is validated like a creation (FirewallRuleValidation: direction, protocol,
            // ports and ranges, address or CIDR block on the external side, name or CIDR on the platform side).
            FirewallRuleValidation.validate(newFirewallRule);
            // A PATCH changes neither the identity nor the creation date of the rule: `replace /id`
            // would have rewritten ANOTHER rule of the tenant (the write is by id).
            newFirewallRule.setId(oldFirewallRule.getId());
            newFirewallRule.setCreated(oldFirewallRule.getCreated());
            if (newFirewallRule.getDescription() == null) {
                newFirewallRule.setDescription("");
            }
            newFirewallRule.setUpdated(this.instantFactory.now());
            return this.firewallRuleRepositoryAdapter.updateFirewallRule(tenant, newFirewallRule);
        }));
    }

    /**
     * Sweep of the writes (2026-10-03): NO permission check — any user of the tenant, even
     * without an assignment, created, changed and deleted the tenant's firewall rules. Now {@code /tenant/admin} on
     * the
     * tenant (the Tenant Administrator).
     */
    private <T> Mono<T> asTenantAdministrator(Tenant tenant, Mono<T> work) {
        return this.rbacService.doIfPermission(tenant, graal.systems.security.rbac.CommonActions.TENANT, tenant.getId(),
                graal.systems.security.rbac.CommonActions.TENANT_ADMIN, work);
    }
}

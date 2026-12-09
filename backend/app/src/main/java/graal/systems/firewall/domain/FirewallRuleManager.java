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
        // Lecture réservée à /tenant/admin (2026-10-05, ReadsRequireAPermissionTest) : un membre SANS affectation
        // lisait les règles de pare-feu du locataire.
        // Les gestionnaires de jobs, flux et entrepôts les lisent par le pont (InternalCall, plateforme) : accordé.
        return asTenantAdministrator(tenant, Mono.defer(() -> this.firewallRuleRepositoryAdapter.findFirewallRules(tenant).collectList())).flatMapMany(Flux::fromIterable);
    }

    @Override
    public Mono<FirewallRule> findFirewallRuleById(Tenant tenant, String id) {
        return asTenantAdministrator(tenant, Mono.defer(() -> this.firewallRuleRepositoryAdapter.findFirewallRuleById(tenant, id)));
    }

    @Override
    public Mono<FirewallRule> createFirewallRule(Tenant tenant, FirewallRule rule) {
        return asTenantAdministrator(tenant, Mono.defer(() -> {
            // Validée APRÈS le droit (RightBeforeValidationTest) : un 400 ne dit rien à qui n'a pas /tenant/admin.
            FirewallRuleValidation.validate(rule);
            // `description` est NOT NULL en base et facultative au contrat (et au formulaire de la console).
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
            // La règle PATCHÉE est validée comme une création (FirewallRuleValidation : sens, protocole,
            // ports et plages, adresse ou bloc CIDR du côté externe, nom ou CIDR du côté plateforme).
            FirewallRuleValidation.validate(newFirewallRule);
            // Un PATCH ne change ni l'identité ni la date de création de la règle : `replace /id`
            // aurait réécrit une AUTRE règle du locataire (l'écriture est par id).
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
     * Balayage des écritures (2026-10-03) : AUCUN contrôle de droit — tout utilisateur du locataire, même
     * sans affectation, créait, modifiait et supprimait les règles de pare-feu du locataire. Désormais {@code /tenant/admin} sur le locataire (le Tenant Administrator).
     */
    private <T> Mono<T> asTenantAdministrator(Tenant tenant, Mono<T> work) {
        return this.rbacService.doIfPermission(tenant, graal.systems.security.rbac.CommonActions.TENANT, tenant.getId(),
                graal.systems.security.rbac.CommonActions.TENANT_ADMIN, work);
    }
}

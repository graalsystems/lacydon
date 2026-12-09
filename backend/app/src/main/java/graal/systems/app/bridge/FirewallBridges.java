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
 * Le pont vers le domaine <strong>firewall</strong> : les regles d'acces d'un locataire, lues par
 * {@code system} quand il expose un job, un flux ou un entrepot.
 *
 * <h2>Ce qui est remplace</h2>
 * <p>{@code system/extensions/remote-firewall} : 1 adaptateur, 1 methode, vers
 * {@code GET /firewall/rules} du meme processus.</p>
 *
 * <h2>Meme semantique que l'appel HTTP</h2>
 * <ul>
 *   <li><strong>Identite</strong> : celle du jeton interne ({@link InternalCall}) ;</li>
 *   <li><strong>Locataire</strong> : le port ne recoit qu'un identifiant ; il est resolu par le
 *       {@link TenantManagerInputPort} de firewall, comme l'en-tete {@code X-Tenant} l'etait, et
 *       {@code TENANT_NOT_FOUND} s'il est inconnu.</li>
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

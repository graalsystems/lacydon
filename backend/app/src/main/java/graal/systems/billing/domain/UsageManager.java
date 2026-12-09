package graal.systems.billing.domain;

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

import graal.systems.billing.adapter.UsageRepositoryAdapter;
import graal.systems.billing.port.UsageManagerInputPort;
import graal.systems.core.Tenant;
import graal.systems.core.Usage;
import graal.systems.core.date.InstantFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class UsageManager implements UsageManagerInputPort {

    private final UsageRepositoryAdapter usageRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final graal.systems.security.rbac.RbacService rbacService;

    @Override
    public Mono<Usage> createUsage(Tenant tenant, Usage usage) {
        usage.setCreated(this.instantFactory.now());
        usage.setId(UUID.randomUUID().toString());
        log.debug("Create usage {} ({}/{})...", usage, tenant.getName(), tenant.getId());
        return this.usageRepositoryAdapter.createUsage(tenant, usage);
    }

    @Override
    public Mono<Usage> recordUsage(Tenant tenant, Usage usage) {
        Instant now = this.instantFactory.now();
        if (usage.getCreated() == null || usage.getCreated().isAfter(now)) {
            usage.setCreated(now);
        }
        usage.setId(UUID.randomUUID().toString());
        log.debug("Record usage {} ({}/{})...", usage, tenant.getName(), tenant.getId());
        return this.usageRepositoryAdapter.createUsage(tenant, usage);
    }

    @Override
    public Flux<Usage> findUsages(Tenant tenant, Instant from, Instant to) {
        // Les usages (facturation) de TOUT le locataire : /tenant/admin (2026-10-05, ReadsRequireAPermissionTest —
        // tout membre les lisait). L'administrateur de la plateforme et les appels internes passent (RbacService).
        return BillingReads.asTenantAdministrator(this.rbacService, tenant,
                Flux.defer(() -> this.usageRepositoryAdapter.findUsages(tenant, from, to)));
    }

    @Override
    public Flux<Usage> findUsages(Tenant tenant, Instant from, Instant to, Map<String, String> dimensions) {
        // Ceux d'une ressource : qui peut la lire (projet, job), ou l'administrateur du locataire.
        return this.rbacService.doIfAnyPermissions(tenant, BillingReads.readersOf(tenant, dimensions),
                Flux.defer(() -> this.usageRepositoryAdapter.findUsages(tenant, from, to, dimensions)));
    }
}

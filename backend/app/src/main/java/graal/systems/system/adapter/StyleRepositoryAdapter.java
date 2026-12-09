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

import graal.systems.system.Style;
import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

public interface StyleRepositoryAdapter {

    Mono<Style> findStyle(Tenant tenant);

    Mono<Style> updateStyle(Tenant tenant, Style style);

    /** F9.11 (2026-10-11) : le locataire qui a declare {@code host} comme domaine personnalise, s'il y en a un. */
    Mono<String> findTenantIdByDomain(String host);

    /** Le logo televerse du locataire (vide s'il n'en a pas) : lu SANS authentification par GET /brand/{tenant}/logo. */
    Mono<graal.systems.system.StyleLogo> findLogo(String tenantId);

    Mono<Void> saveLogo(Tenant tenant, graal.systems.system.StyleLogo logo);

    Mono<Void> deleteLogo(Tenant tenant);
}

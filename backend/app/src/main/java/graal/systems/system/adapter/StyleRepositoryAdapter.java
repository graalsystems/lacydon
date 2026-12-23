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

    /** F9.11 (2026-10-11): the tenant that declared {@code host} as a custom domain, if there is one. */
    Mono<String> findTenantIdByDomain(String host);

    /**
     * The logo uploaded by the tenant (empty if it has none): read WITHOUT authentication by GET
     * /brand/{tenant}/logo.
     */
    Mono<graal.systems.system.StyleLogo> findLogo(String tenantId);

    Mono<Void> saveLogo(Tenant tenant, graal.systems.system.StyleLogo logo);

    Mono<Void> deleteLogo(Tenant tenant);
}

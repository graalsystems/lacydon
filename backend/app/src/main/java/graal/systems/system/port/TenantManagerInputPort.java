package graal.systems.system.port;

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

public interface TenantManagerInputPort {

    Mono<Tenant> findTenantById(String id);

    Mono<Style> findStyle(Tenant tenant);

    Mono<Style> updateStyle(Tenant tenant, Style oldStyle, Style newStyle);

    /** F9.11 (2026-10-11): the tenant that declared {@code host} as its custom domain (empty otherwise). */
    Mono<Tenant> findTenantByDomain(String host);

    /** White label (2026-11-17): the uploaded logo of a tenant, public (empty if it has none). */
    Mono<graal.systems.system.StyleLogo> findLogo(String tenantId);

    /** Verifies (size, type, inert content) and stores the logo, then points {@code logo_url} to it. {@code /tenant/admin}. */
    Mono<Style> putLogo(Tenant tenant, String contentType, byte[] content);

    /** Removes the uploaded logo and the {@code logo_url} that pointed to it. {@code /tenant/admin}. */
    Mono<Style> deleteLogo(Tenant tenant);

}

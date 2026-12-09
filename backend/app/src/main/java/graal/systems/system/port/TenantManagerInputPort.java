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

    /** F9.11 (2026-10-11) : le locataire qui a declare {@code host} comme domaine personnalise (vide sinon). */
    Mono<Tenant> findTenantByDomain(String host);

    /** Marque blanche (2026-11-17) : le logo televerse d'un locataire, public (vide s'il n'en a pas). */
    Mono<graal.systems.system.StyleLogo> findLogo(String tenantId);

    /** Verifie (taille, type, contenu inerte) et range le logo, puis pointe {@code logo_url} dessus. {@code /tenant/admin}. */
    Mono<Style> putLogo(Tenant tenant, String contentType, byte[] content);

    /** Retire le logo televerse et le {@code logo_url} qui y pointait. {@code /tenant/admin}. */
    Mono<Style> deleteLogo(Tenant tenant);

}

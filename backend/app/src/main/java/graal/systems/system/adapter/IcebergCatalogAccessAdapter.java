package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

/**
 * Port sortant : l'accès au catalogue Iceberg REST (ADR 0087, Polaris) dont a besoin l'adaptateur SQL —
 * savoir s'il est le catalogue de Trino, et y créer le namespace d'un locataire. Implémenté par
 * {@code graal.systems.system.iceberg.PolarisCatalog} ; deux adaptateurs ne se parlent que par un port
 * (règle R3 de {@code HexagonalArchitectureTest}).
 */
public interface IcebergCatalogAccessAdapter {

    /** Polaris est armé (URL configurée, émetteur OIDC présent). */
    boolean enabled();

    /** Polaris est LE catalogue de Trino et des runs ({@code graal.iceberg.catalog=rest}). */
    boolean rest();

    /** Crée (ou retrouve) le namespace {@code t_<locataire>} et ses rôles dans Polaris ; rend son nom. */
    Mono<String> ensureTenantNamespace(Tenant tenant);
}

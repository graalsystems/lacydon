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
 * Outbound port: the access to the Iceberg REST catalog (ADR 0087, Polaris) that the SQL adapter needs —
 * knowing whether it is Trino's catalog, and creating a tenant's namespace there. Implemented by
 * {@code graal.systems.system.iceberg.PolarisCatalog}; two adapters only talk to each other through a port
 * (rule R3 of {@code HexagonalArchitectureTest}).
 */
public interface IcebergCatalogAccessAdapter {

    /** Polaris is armed (URL configured, OIDC issuer present). */
    boolean enabled();

    /** Polaris is THE catalog of Trino and of the runs ({@code graal.iceberg.catalog=rest}). */
    boolean rest();

    /** Creates (or finds) the {@code t_<tenant>} namespace and its roles in Polaris; returns its name. */
    Mono<String> ensureTenantNamespace(Tenant tenant);
}

package graal.systems.iam.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.iam.ScimConfiguration;
import reactor.core.publisher.Mono;

import java.time.Instant;

/** The SCIM configuration of tenants ({@code s_iam.scim_configuration}, ADR 0121). */
public interface ScimConfigurationRepositoryAdapter {

    /** The tenant's configuration, empty if it has none. */
    Mono<ScimConfiguration> findConfiguration(String tenantId);

    /** Writes (creates or replaces) the tenant's configuration. */
    Mono<ScimConfiguration> saveConfiguration(ScimConfiguration configuration);

    /** Removes the configuration: no token accepted any more. Returns true if a row existed. */
    Mono<Boolean> deleteConfiguration(String tenantId);

    /**
     * Records the last use, at most one write per minute and per tenant (a SCIM server receives bursts:
     * one write per request would be a cost without information).
     */
    Mono<Void> touch(String tenantId, Instant now);
}

package graal.systems.iam.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.iam.MfaPolicy;
import reactor.core.publisher.Mono;

/** F8.8 (2026-10-11): the tenant's two-factor policy, under {@code /tenant/admin}. */
public interface MfaPolicyManagerInputPort {

    Mono<MfaPolicy> findPolicy(Tenant tenant);

    Mono<MfaPolicy> updatePolicy(Tenant tenant, MfaPolicy policy);

    /**
     * Resynchronizes the accounts subject under {@code ADMINS} (after assigning or removing
     * the Tenant Administrator role). No effect outside {@code ADMINS}; never a propagated error.
     */
    Mono<Void> resyncAdministrators(Tenant tenant);
}

package graal.systems.iam.adapter;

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

import java.util.List;

/** F8.8 (2026-10-11): the two-factor policy, as the identity server applies it. */
public interface RemoteMfaPolicyAdapter {

    /** The policy in place in the tenant's realm (read back, never assumed). */
    Mono<MfaPolicy> findPolicy(Tenant tenant);

    /**
     * Applies {@code policy} to the realm; for {@code ADMINS}, {@code administrators} are the accounts
     * (Keycloak ids) to make subject — the others are removed from it.
     */
    Mono<Void> applyPolicy(Tenant tenant, MfaPolicy policy, List<String> administrators);
}

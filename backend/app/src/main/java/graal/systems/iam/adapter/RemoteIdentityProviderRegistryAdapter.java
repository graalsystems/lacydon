package graal.systems.iam.adapter;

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

import graal.systems.core.Tenant;
import graal.systems.iam.IdentityProvider;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Set;

public interface RemoteIdentityProviderRegistryAdapter {

    Mono<IdentityProvider> createIdentityProvider(Tenant tenant, IdentityProvider identityProvider);

    Mono<Void> deleteIdentityProvider(Tenant tenant, IdentityProvider identityProvider);

    /** Carries over to the identity server what it holds: display name, client id and client secret. */
    Mono<Void> updateIdentityProvider(Tenant tenant, IdentityProvider identityProvider);

    /**
     * ADR 0128: the provider to which login to the tenant's realm AUTOMATICALLY REDIRECTS (its id,
     * alias at the identity server), or {@code null} to show the realm's form. Idempotent.
     */
    Mono<Void> redirectByDefault(Tenant tenant, String identityProviderId);

    /**
     * ADR 0129 — RESERVED TO THE OPERATOR'S DECLARATION ({@code api.declaredIdentityProviders}), never called by
     * {@code IdentityProviderManager} nor reachable through the public API: {@code linked} providers AUTOMATICALLY
     * link, by email address, the existing realm account on first sign-in (address considered
     * verified); if {@code revokeOthers}, any other provider of the realm that did so stops doing it. Deletes
     * nothing. Returns the changes made (empty: nothing written).
     */
    Mono<List<String>> convergeEmailLinking(Tenant tenant, Set<String> linked, boolean revokeOthers);

}

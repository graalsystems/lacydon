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
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface LocalIdentityProviderRepositoryAdapter {

    Mono<IdentityProvider> createIdentityProvider(Tenant tenant, IdentityProvider IdentityProvider);

    Mono<Void> deleteIdentityProviderById(Tenant tenant, String id);

    Mono<Void> deleteIdentityProvider(Tenant tenant);

    Mono<IdentityProvider> updateIdentityProvider(Tenant tenant, IdentityProvider IdentityProvider);

    Flux<IdentityProvider> findIdentityProviders(Tenant tenant);

    Mono<IdentityProvider> findIdentityProviderById(Tenant tenant, String id);

}

package graal.systems.iam.port;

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

import graal.systems.core.Identity;
import graal.systems.core.Tenant;
import graal.systems.iam.IdentityProvider;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface IdentityProviderManagerInputPort {

    Flux<IdentityProvider> findIdentityProviders(Tenant tenant);

    Mono<IdentityProvider> findIdentityProviderById(Tenant tenant, String id);

    Mono<IdentityProvider> createIdentityProvider(Tenant tenant, IdentityProvider identityProvider);

    Mono<IdentityProvider> updateIdentityProvider(Tenant tenant, IdentityProvider oldIdentity, IdentityProvider newIdentityProvider);

    Mono<IdentityProvider> deleteIdentityProviderById(Tenant tenant, String id);
}

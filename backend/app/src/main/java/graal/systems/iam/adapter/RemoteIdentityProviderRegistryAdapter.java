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

public interface RemoteIdentityProviderRegistryAdapter {

    Mono<IdentityProvider> createIdentityProvider(Tenant tenant, IdentityProvider identityProvider);

    Mono<Void> deleteIdentityProvider(Tenant tenant, IdentityProvider identityProvider);

    /** Reporte sur le serveur d'identité ce qu'il porte : nom affiché, identifiant et secret client. */
    Mono<Void> updateIdentityProvider(Tenant tenant, IdentityProvider identityProvider);

}

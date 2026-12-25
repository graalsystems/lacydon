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

import graal.systems.core.Identity;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

public interface LocalIdentityRepositoryAdapter {

    Mono<Identity> createIdentity(Tenant tenant, Identity identity);

    Mono<Void> deleteIdentityById(Tenant tenant, String id);

    Mono<Void> deleteIdentities(Tenant tenant);

    Mono<Identity> updateIdentity(Tenant tenant, Identity identity);

    Flux<Identity> findIdentities(Tenant tenant);

    Mono<Identity> findIdentityById(Tenant tenant, String id);

    Mono<Identity> findIdentityByName(Tenant tenant, String name);

    /** Those of {@code ids} that exist in the tenant, in no particular order. */
    Flux<Identity> findIdentitiesByIds(Tenant tenant, List<String> ids);
}

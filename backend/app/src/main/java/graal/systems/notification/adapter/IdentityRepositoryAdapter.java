package graal.systems.notification.adapter;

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

public interface IdentityRepositoryAdapter {

    Flux<Identity> findIdentities(Tenant tenant);

    Mono<Identity> findIdentityById(Tenant tenant, String id);

}

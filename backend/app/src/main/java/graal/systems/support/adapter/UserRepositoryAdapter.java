package graal.systems.support.adapter;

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
import graal.systems.core.User;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface UserRepositoryAdapter {

    Flux<User> findUsers(Tenant tenant);

    Mono<User> findUserById(Tenant tenant, String id);

    Mono<User> createUser(Tenant tenant, User user);

    Mono<User> findUserByRemoteUserId(Tenant tenant, String remoteUserId);

}

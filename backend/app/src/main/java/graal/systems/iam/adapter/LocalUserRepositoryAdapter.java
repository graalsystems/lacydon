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
import graal.systems.core.User;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

public interface LocalUserRepositoryAdapter {

    Mono<User> createUser(Tenant tenant, User user);

    Mono<Void> deleteUserById(Tenant tenant, String id);

    Mono<Void> deleteUsers(Tenant tenant);

    Mono<User> updateUser(Tenant tenant, User user);

    /**
     * Writes ONLY {@code firstname}, {@code lastname}, {@code description} and {@code updated}; returns the row as
     * it is after the write (lock, email… set in the meantime included). 404 if the row no longer exists.
     */
    Mono<User> updateProfile(Tenant tenant, User user);

    Flux<User> findUsers(Tenant tenant);

    Mono<User> findUserById(Tenant tenant, String id);

    Mono<User> findUserByUsername(Tenant tenant, String username);

    Mono<User> findUserByRemoteUserId(Tenant tenant, String externalUserId);

    Flux<User> findUsersByRemoteUserIds(Tenant tenant, List<String> remoteUserIds);

    /** Those of {@code ids} that exist in the tenant, in no particular order. */
    Flux<User> findUsersByIds(Tenant tenant, List<String> ids);
}

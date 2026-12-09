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
     * N'écrit QUE {@code firstname}, {@code lastname}, {@code description} et {@code updated} ; rend la ligne telle
     * qu'elle est après l'écriture (verrou, courriel… posés entre-temps compris). 404 si la ligne n'existe plus.
     */
    Mono<User> updateProfile(Tenant tenant, User user);

    Flux<User> findUsers(Tenant tenant);

    Mono<User> findUserById(Tenant tenant, String id);

    Mono<User> findUserByUsername(Tenant tenant, String username);

    Mono<User> findUserByRemoteUserId(Tenant tenant, String externalUserId);

    Flux<User> findUsersByRemoteUserIds(Tenant tenant, List<String> remoteUserIds);
}

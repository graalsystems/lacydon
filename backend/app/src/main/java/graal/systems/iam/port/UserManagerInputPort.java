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

import graal.systems.core.AuditLog;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface UserManagerInputPort {

    Flux<AuditLog> getAuditLogs(Tenant tenant, User user);

    Flux<AuditLog> getAuditLogs(Tenant tenant);

    Flux<User> findUsers(Tenant tenant);

    Mono<User> findUserById(Tenant tenant, String id);

    Mono<User> findUserByUsername(Tenant tenant, String username);

    Mono<User> updateUser(Tenant tenant, User oldUser, User newUser);

    Mono<User> findUserByRemoteUserId(Tenant tenant, String remoteUserId);

    Mono<User> createUser(Tenant tenant, User user);

    Mono<User> deleteUserById(Tenant tenant, String id);

}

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

import graal.systems.core.Group;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface GroupManagerInputPort {

    Flux<Group> findGroups(Tenant tenant);

    Mono<Group> findGroupByName(Tenant tenant, String name);

    Mono<Group> findGroupById(Tenant tenant, String id);

    Mono<Group> createGroup(Tenant tenant, Group group);

    Mono<Group> updateGroup(Tenant tenant, Group oldGroup, Group newGroup);

    Mono<Group> deleteGroupById(Tenant tenant, String id);

    /** The members of the group, under {@code /group/read} on it (debt 18). */
    Flux<User> findMembers(Tenant tenant, Group group);

    /**
     * Adds a user OF THE TENANT to the group, under {@code /group/grant} on it: being a member
     * means receiving all the group's assignments. Idempotent; {@code false} if the user
     * does not exist in this tenant.
     */
    Mono<Boolean> addMember(Tenant tenant, Group group, String userId);

    /** Removes the membership, under {@code /group/grant}; {@code false} if the user was not a member. */
    Mono<Boolean> removeMember(Tenant tenant, Group group, String userId);
}

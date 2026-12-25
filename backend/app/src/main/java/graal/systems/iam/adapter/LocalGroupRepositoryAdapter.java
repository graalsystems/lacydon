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

import graal.systems.core.Group;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

public interface LocalGroupRepositoryAdapter {

    Mono<Group> createGroup(Tenant tenant, Group group);

    Mono<Void> deleteGroupById(Tenant tenant, String id);

    Mono<Void> deleteGroups(Tenant tenant);

    Mono<Group> updateGroup(Tenant tenant, Group group);

    Flux<Group> findGroups(Tenant tenant);

    Mono<Group> findGroupById(Tenant tenant, String id);

    Mono<Group> findGroupByName(Tenant tenant, String name);

    /** The ids of the group members ({@code s_iam.group_member}, debt 18). */
    Flux<String> findMemberIds(Tenant tenant, String groupId);

    /** Idempotent: a member already present is not an error. */
    Mono<Void> addMember(Tenant tenant, String groupId, String userId);

    /** {@code true} if a membership was removed, {@code false} if the user was not a member. */
    Mono<Boolean> removeMember(Tenant tenant, String groupId, String userId);

    /** Those of {@code ids} that exist in the tenant, in no particular order. */
    Flux<Group> findGroupsByIds(Tenant tenant, List<String> ids);
}

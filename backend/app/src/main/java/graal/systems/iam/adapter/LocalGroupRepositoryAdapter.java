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

public interface LocalGroupRepositoryAdapter {

    Mono<Group> createGroup(Tenant tenant, Group group);

    Mono<Void> deleteGroupById(Tenant tenant, String id);

    Mono<Void> deleteGroups(Tenant tenant);

    Mono<Group> updateGroup(Tenant tenant, Group group);

    Flux<Group> findGroups(Tenant tenant);

    Mono<Group> findGroupById(Tenant tenant, String id);

    Mono<Group> findGroupByName(Tenant tenant, String name);

    /** Les identifiants des membres du groupe ({@code s_iam.group_member}, dette 18). */
    Flux<String> findMemberIds(Tenant tenant, String groupId);

    /** Idempotent : un membre déjà présent n'est pas une erreur. */
    Mono<Void> addMember(Tenant tenant, String groupId, String userId);

    /** {@code true} si une appartenance a été retirée, {@code false} si l'utilisateur n'était pas membre. */
    Mono<Boolean> removeMember(Tenant tenant, String groupId, String userId);

}

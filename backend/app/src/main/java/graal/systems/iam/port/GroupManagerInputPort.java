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

    /** Les membres du groupe, sous {@code /group/read} sur lui (dette 18). */
    Flux<User> findMembers(Tenant tenant, Group group);

    /**
     * Ajoute un utilisateur DU LOCATAIRE au groupe, sous {@code /group/grant} sur lui : être membre,
     * c'est recevoir toutes les affectations du groupe. Idempotent ; {@code false} si l'utilisateur
     * n'existe pas dans ce locataire.
     */
    Mono<Boolean> addMember(Tenant tenant, Group group, String userId);

    /** Retire l'appartenance, sous {@code /group/grant} ; {@code false} si l'utilisateur n'était pas membre. */
    Mono<Boolean> removeMember(Tenant tenant, Group group, String userId);
}

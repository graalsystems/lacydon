package graal.systems.iam.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.Group;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.RoleAndAssignment;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.iam.adapter.RoleRepositoryAdapter;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Objects;

/**
 * Qui lit l'annuaire du locataire ({@code GET /users}, {@code GET /groups}) — ADR 0121 §5.
 *
 * <p>Les droits de l'annuaire ({@code /user/read}, {@code /group/read} sur le locataire : Tenant Member et au-dessus),
 * OU {@code /project/grant} sur AU MOINS UN projet du locataire. Le lead d'un projet (Project Owner) doit pouvoir
 * choisir à qui donner un rôle sur SON projet sans recevoir Tenant Member, qui ouvre la lecture de tout le locataire
 * (jobs, secrets, entrepôts…). Aucun autre droit ne change : les fiches restent anonymisées comme pour un membre.</p>
 *
 * <p>Les projets candidats sont ceux où l'utilisateur porte une affectation, directement ou par un de ses groupes ;
 * le droit est ensuite vérifié par le RBAC sur chacun (le rôle doit vraiment porter {@code /project/grant} : un
 * Project Contributor n'ouvre rien).</p>
 */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class DirectoryReaders {

    private final RbacService rbacService;
    private final RoleRepositoryAdapter roleRepositoryAdapter;

    /** {@code action} si l'appelant lit l'annuaire ; sinon le refus habituel du RBAC (403, noté au journal d'audit). */
    public <T> Mono<T> doIfDirectoryReader(Tenant tenant, List<Scope> directory, Mono<T> action) {
        return this.rbacService.hasAnyPermissions(tenant, directory)
                .flatMap(allowed -> allowed ? Mono.just(true) : leadsAProject(tenant))
                .flatMap(allowed -> allowed ? action : this.rbacService.doIfAnyPermissions(tenant, directory, action));
    }

    /** Vrai si l'appelant, un UTILISATEUR, détient {@code /project/grant} sur au moins un projet du locataire. */
    Mono<Boolean> leadsAProject(Tenant tenant) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .cast(InternalAuthentication.class)
                .filter(a -> AuthenticationType.USER.equals(a.getType()) && a.getUser() != null && a.getUser().getId() != null)
                .flatMap(a -> candidateProjects(tenant, a.getUser())
                        .concatMap(project -> this.rbacService.hasPermission(tenant,
                                Scope.of(CommonActions.PROJECT, project, CommonActions.PROJECT_GRANT)))
                        .any(Boolean::booleanValue))
                .defaultIfEmpty(false);
    }

    private Flux<String> candidateProjects(Tenant tenant, User user) {
        Flux<RoleAndAssignment> direct = this.roleRepositoryAdapter.findRolesAssignedForUser(tenant, user);
        Flux<RoleAndAssignment> byGroups = this.roleRepositoryAdapter.findGroupIdsForUser(tenant, user.getId())
                .concatMap(groupId -> {
                    Group group = new Group();
                    group.setId(groupId);
                    return this.roleRepositoryAdapter.findRolesAssignedForGroup(tenant, group);
                });
        return Flux.concat(direct, byGroups)
                .map(RoleAndAssignment::getAssignment)
                .filter(Objects::nonNull)
                .filter(assignment -> CommonActions.PROJECT.equals(assignment.getResourceType()) && assignment.getResourceId() != null)
                .map(assignment -> assignment.getResourceId())
                .distinct();
    }
}

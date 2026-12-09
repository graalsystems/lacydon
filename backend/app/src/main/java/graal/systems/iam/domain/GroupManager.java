package graal.systems.iam.domain;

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

import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.core.Group;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.date.InstantFactory;
import graal.systems.core.ConflictException;
import graal.systems.iam.ScimAttributes;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.adapter.LocalGroupRepositoryAdapter;
import graal.systems.iam.adapter.LocalUserRepositoryAdapter;
import graal.systems.iam.port.GroupManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class GroupManager implements GroupManagerInputPort {

    private final InstantFactory instantFactory;
    private final LocalGroupRepositoryAdapter localGroupRepositoryAdapter;
    private final LocalUserRepositoryAdapter localUserRepositoryAdapter;
    private final RbacService rbacService;
    private final DirectoryReaders directoryReaders;

    /**
     * Les groupes sont de l'annuaire (2026-10-03) : {@code /group/read} OU {@code /user/read} sur le
     * locataire. {@code /user/read} suffit pour que le formulaire de partage d'un Project Owner
     * (Tenant Member) propose les groupes ; un jeton sans affectation n'y lit plus rien.
     */
    @Override
    public Flux<Group> findGroups(Tenant tenant) {
        // ADR 0121 §5 : aussi pour le lead d'un projet (/project/grant sur au moins un projet du locataire).
        return this.directoryReaders.doIfDirectoryReader(tenant, directory(tenant),
                        this.localGroupRepositoryAdapter.findGroups(tenant).collectList())
                .flatMapMany(Flux::fromIterable);
    }

    private static List<Scope> directory(Tenant tenant) {
        return List.of(Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.GROUP_READ),
                Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.USER_READ));
    }

    @Override
    public Mono<Group> findGroupByName(Tenant tenant, String name) {
        return this.localGroupRepositoryAdapter.findGroupByName(tenant, name);
    }

    /** Même règle que la liste ; un groupe inconnu reste vide (404) pour qui a le droit de lire l'annuaire. */
    @Override
    public Mono<Group> findGroupById(Tenant tenant, String id) {
        return this.directoryReaders.doIfDirectoryReader(tenant, directory(tenant),
                this.localGroupRepositoryAdapter.findGroupById(tenant, id));
    }

    @Override
    public Mono<Group> createGroup(Tenant tenant, Group group) {
        Instant now = this.instantFactory.now();
        group.setUpdated(now);
        group.setCreated(now);
        group.setId(UUID.randomUUID().toString());
        // ADR 0121 §4 : seul le serveur SCIM pose l'origine `scim` (un groupe ainsi marqué n'est plus modifiable ici).
        withoutScimOrigin(group);
        // Audit du 2026-10-03 (dette 18) : ni la création ni la suppression ne vérifiaient AUCUN droit
        // — tout utilisateur du locataire créait et supprimait des groupes. Seul le Tenant
        // Administrator (`/*`) porte `/group/*` dans le catalogue seedé.
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.GROUP_CREATE,
                this.localGroupRepositoryAdapter.createGroup(tenant, group));
    }

    @Override
    public Mono<Group> updateGroup(Tenant tenant, Group oldGroup, Group newGroup) {
        return this.rbacService.doIfPermission(tenant, CommonActions.GROUP, oldGroup.getId(), CommonActions.GROUP_EDIT,
                Mono.defer(() -> {
                    if (ScimAttributes.isScimGroup(oldGroup)) {
                        return Mono.error(managedByScim(oldGroup));
                    }
                    withoutScimOrigin(newGroup);
                    return this.localGroupRepositoryAdapter.updateGroup(tenant, newGroup);
                })
        );
    }

    /** 409 (ADR 0121 §4) : un groupe de l'annuaire ne se renomme, ne se supprime ni ne change de membres que par SCIM. */
    private static ConflictException managedByScim(Group group) {
        return new ConflictException(StandardErrorCodes.GROUP_MANAGED_BY_SCIM.getError(group.getId()));
    }

    private static void withoutScimOrigin(Group group) {
        if (group.getMetadata() != null && ScimAttributes.ORIGIN.equals(ScimAttributes.text(group.getMetadata(), ScimAttributes.META_ORIGIN))) {
            group.getMetadata().any().remove(ScimAttributes.META_ORIGIN);
        }
    }

    @Override
    public Mono<Group> deleteGroupById(Tenant tenant, String id) {
        return this.localGroupRepositoryAdapter.findGroupById(tenant, id)
                .flatMap(group -> this.rbacService.doIfPermission(tenant, CommonActions.GROUP, id, CommonActions.GROUP_DELETE,
                        Mono.defer(() -> {
                            if (group.isLocked()) {
                                return Mono.error(StandardErrorCodes.GROUP_LOCKED.wrapAsException(id));
                            }
                            if (ScimAttributes.isScimGroup(group)) {
                                return Mono.error(managedByScim(group));
                            }
                            return this.localGroupRepositoryAdapter.deleteGroupById(tenant, id)
                                    .thenReturn(group);
                        })));
    }

    @Override
    public Flux<User> findMembers(Tenant tenant, Group group) {
        return this.rbacService.doIfPermission(tenant, CommonActions.GROUP, group.getId(), CommonActions.GROUP_READ,
                        this.localGroupRepositoryAdapter.findMemberIds(tenant, group.getId())
                                .concatMap(userId -> this.localUserRepositoryAdapter.findUserById(tenant, userId))
                                .map(GroupManager::withoutPassword)
                                .collectList())
                .flatMapMany(Flux::fromIterable);
    }

    @Override
    public Mono<Boolean> addMember(Tenant tenant, Group group, String userId) {
        // Le droit d'abord, puis l'existence : un appelant sans /group/grant n'apprend pas quels
        // identifiants d'utilisateur existent. Un utilisateur d'un AUTRE locataire est introuvable ici.
        return this.rbacService.doIfPermission(tenant, CommonActions.GROUP, group.getId(), CommonActions.GROUP_GRANT,
                Mono.defer(() -> ScimAttributes.isScimGroup(group) ? Mono.<Boolean>error(managedByScim(group))
                        : this.localUserRepositoryAdapter.findUserById(tenant, userId)
                        .flatMap(user -> this.localGroupRepositoryAdapter.addMember(tenant, group.getId(), user.getId())
                                .thenReturn(true))
                        .defaultIfEmpty(false)));
    }

    @Override
    public Mono<Boolean> removeMember(Tenant tenant, Group group, String userId) {
        return this.rbacService.doIfPermission(tenant, CommonActions.GROUP, group.getId(), CommonActions.GROUP_GRANT,
                Mono.defer(() -> ScimAttributes.isScimGroup(group) ? Mono.<Boolean>error(managedByScim(group))
                        : this.localGroupRepositoryAdapter.removeMember(tenant, group.getId(), userId)));
    }

    private static User withoutPassword(User user) {
        user.setPassword("***************");
        return user;
    }
}

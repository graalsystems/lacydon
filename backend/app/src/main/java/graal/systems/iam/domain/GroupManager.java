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
import java.util.Objects;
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
    private final TenantAdministrators administrators;

    /**
     * Groups belong to the directory (2026-10-03): {@code /group/read} OR {@code /user/read} on the
     * tenant. {@code /user/read} is enough for the sharing form of a Project Owner
     * (Tenant Member) to offer the groups; a token without an assignment reads nothing there any more.
     */
    @Override
    public Flux<Group> findGroups(Tenant tenant) {
        // ADR 0121 §5: also for a project lead (/project/grant on at least one project of the tenant).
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

    /** Same rule as the list; an unknown group remains empty (404) for whoever may read the directory. */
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
        // ADR 0121 §4: only the SCIM server sets the `scim` origin (a group so marked can no longer be changed here).
        withoutScimOrigin(group);
        // Audit of 2026-10-03 (debt 18): neither creation nor deletion checked ANY permission
        // — any user of the tenant could create and delete groups. Only the Tenant
        // Administrator (`/*`) holds `/group/*` in the seeded catalog.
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

    /** 409 (ADR 0121 §4): a directory group is only renamed, deleted or has its members changed through SCIM. */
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
                            return this.administrators.protectGroup(tenant, id, Mono.defer(() ->
                                    this.localGroupRepositoryAdapter.deleteGroupById(tenant, id).thenReturn(group)));
                        })));
    }

    /** How many members one statement reads. */
    private static final int MEMBERS_PER_READ = 500;

    @Override
    public Flux<User> findMembers(Tenant tenant, Group group) {
        // The ids whole, then the users by sets. One read per member behind the open list of ids never came back inside the
        // transaction of a caller, where everything is on one connection: a group of 33 people was enough.
        return this.rbacService.doIfPermission(tenant, CommonActions.GROUP, group.getId(), CommonActions.GROUP_READ,
                        this.localGroupRepositoryAdapter.findMemberIds(tenant, group.getId())
                                .collectList()
                                .flatMap(ids -> Flux.fromIterable(ids)
                                        .buffer(MEMBERS_PER_READ)
                                        .concatMap(slice -> this.localUserRepositoryAdapter.findUsersByIds(tenant, slice))
                                        .collectMap(User::getId)
                                        .map(users -> ids.stream()
                                                .map(users::get)
                                                .filter(Objects::nonNull)
                                                .map(GroupManager::withoutPassword)
                                                .toList())))
                .flatMapMany(Flux::fromIterable);
    }

    @Override
    public Mono<Boolean> addMember(Tenant tenant, Group group, String userId) {
        // The permission first, then existence: a caller without /group/grant does not learn which
        // user ids exist. A user of ANOTHER tenant cannot be found here.
        return this.rbacService.doIfPermission(tenant, CommonActions.GROUP, group.getId(), CommonActions.GROUP_GRANT,
                Mono.defer(() -> ScimAttributes.isScimGroup(group) ? Mono.<Boolean>error(managedByScim(group))
                        : this.administrators.protectGroup(tenant, group.getId(), Mono.defer(() ->
                        this.localUserRepositoryAdapter.findUserById(tenant, userId)
                                .flatMap(user -> this.localGroupRepositoryAdapter.addMember(tenant, group.getId(), user.getId())
                                        .thenReturn(true))
                                .defaultIfEmpty(false)))));
    }

    @Override
    public Mono<Boolean> removeMember(Tenant tenant, Group group, String userId) {
        return this.rbacService.doIfPermission(tenant, CommonActions.GROUP, group.getId(), CommonActions.GROUP_GRANT,
                Mono.defer(() -> ScimAttributes.isScimGroup(group) ? Mono.<Boolean>error(managedByScim(group))
                        : this.administrators.protectGroup(tenant, group.getId(), Mono.defer(() ->
                        this.localGroupRepositoryAdapter.removeMember(tenant, group.getId(), userId)))));
    }

    private static User withoutPassword(User user) {
        user.setPassword("***************");
        return user;
    }
}

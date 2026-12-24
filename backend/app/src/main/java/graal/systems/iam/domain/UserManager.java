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
import graal.systems.core.*;
import graal.systems.core.Error;
import graal.systems.core.date.InstantFactory;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.adapter.LocalUserRepositoryAdapter;
import graal.systems.iam.adapter.RemoteUserRegistryAdapter;
import graal.systems.iam.port.UserManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class UserManager implements UserManagerInputPort {

    private final LocalUserRepositoryAdapter localUserRepositoryAdapter;
    private final RemoteUserRegistryAdapter remoteUserRegistryAdapter;
    private final RbacService rbacService;
    private final InstantFactory instantFactory;
    private final DirectoryReaders directoryReaders;
    private final TenantAdministrators administrators;

    @Override
    public Flux<AuditLog> getAuditLogs(Tenant tenant, User user) {
        // The logins of a user (IPs included): the user themselves, or whoever reads the tenant's audit (2026-10-05;
        // before, whoever read the directory read everyone's logins).
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .map(a -> a instanceof InternalAuthentication internal && internal.getUser() != null
                        && user.getId() != null && user.getId().equals(internal.getUser().getId()))
                .defaultIfEmpty(false)
                .flatMapMany(self -> self ? this.remoteUserRegistryAdapter.getAuditLogs(tenant, user)
                        : this.rbacService.doIfAnyPermissions(tenant, auditReaders(tenant), this.remoteUserRegistryAdapter.getAuditLogs(tenant, user)));
    }

    /** Reading the tenant's audit: /tenant/admin or /audit/read, like the action log (AuditActionManager). */
    private static List<Scope> auditReaders(Tenant tenant) {
        return List.of(Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN),
                Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.AUDIT_READ));
    }

    @Override
    public Flux<AuditLog> getAuditLogs(Tenant tenant) {
        // The logins of ALL the tenant's users, IPs and records included, checked NO permission
        // (2026-10-05): any member could read them. /tenant/admin or /audit/read.
        return this.rbacService.doIfAnyPermissions(tenant, auditReaders(tenant), Flux.defer(() -> tenantAuditLogs(tenant)));
    }

    private Flux<AuditLog> tenantAuditLogs(Tenant tenant) {
        return this.remoteUserRegistryAdapter.getAuditLogs(tenant).collectList()
                .flatMapMany(e -> {
                    List<String> remoteUserIds = e.stream().map(Tuple2::getT1).collect(Collectors.toList());

                    return this.localUserRepositoryAdapter.findUsersByRemoteUserIds(tenant, remoteUserIds)
                            .collectMap(User::getRemoteUserId, user -> user)
                            .flatMapMany(users -> Flux.fromIterable(e).map(i -> {
                                AuditLog auditLog = i.getT2();
                                auditLog.setUser(users.get(i.getT1()));
                                return auditLog;
                            }));
                });
    }

    /**
     * The tenant's directory, under {@code /user/read} on it (2026-10-03): Tenant Member, Tenant
     * Privileged and Tenant Administrator carry it in the catalog. Before, ANY token of the tenant could
     * read it — a user without any assignment, and a job identity, hence the code that a run
     * executes (names, emails, Keycloak links). The bridges call under {@code InternalCall}.
     */
    @Override
    public Flux<User> findUsers(Tenant tenant) {
        // ADR 0121 §5: also for whoever holds /project/grant on at least one project of the tenant (a project
        // lead chooses whom to give a role without receiving Tenant Member).
        return this.directoryReaders.doIfDirectoryReader(tenant,
                        List.of(Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.USER_READ)),
                        this.localUserRepositoryAdapter.findUsers(tenant).map(anon()).collectList())
                .flatMapMany(Flux::fromIterable);
    }

    /** A record: one's own always, someone else's under {@code /user/read} on the tenant. */
    @Override
    public Mono<User> findUserById(Tenant tenant, String id) {
        Mono<User> user = this.localUserRepositoryAdapter.findUserById(tenant, id).map(anon());
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .cast(InternalAuthentication.class)
                .filter(a -> a.getUser() != null && id.equals(a.getUser().getId()))
                .flatMap(self -> user)
                .switchIfEmpty(Mono.defer(() -> this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(),
                        CommonActions.USER_READ, user)));
    }

    /**
     * What a user changes about THEMSELVES without a permission (ALLOWLIST, security review of 2026-12-06): their
     * display
     * name and their description — what the console edits in a record. The email is not in it: it goes to
     * Keycloak without verification and designates the account that a SCIM directory ADOPTS ({@code
     * ScimManager#designates}),
     * like the login name.
     */
    static final Set<String> SELF_EDITABLE = Set.of("firstname", "lastname", "description");

    /**
     * All the other fields of the record (JSON name), compared before/after the patch. {@code password} is not in
     * it:
     * write-only, it is absent from the patched document, refused by the handler (USER_PASSWORD_NOT_PATCHABLE) and
     * never written by {@code updateUser}. A field added to {@link User} must be filed here or in
     * {@link #SELF_EDITABLE} ({@code SelfEditableUserFieldsTest}).
     */
    static final Map<String, Function<User, Object>> NOT_SELF_EDITABLE;

    static {
        Map<String, Function<User, Object>> fields = new LinkedHashMap<>();
        fields.put("id", User::getId);
        fields.put("origin", User::getOrigin);
        fields.put("username", User::getUsername);
        // an unknown link is omitted from the patched document: '' in the database comes back null, no change
        fields.put("remote_user_id", user -> Objects.toString(user.getRemoteUserId(), ""));
        fields.put("email", User::getEmail);
        fields.put("created", User::getCreated);
        fields.put("updated", User::getUpdated);
        fields.put("metadata", User::getMetadata);
        fields.put("locked", User::isLocked);
        NOT_SELF_EDITABLE = Collections.unmodifiableMap(fields);
    }

    /** The fields outside the allowlist that the patch changes (empty: the patch stays within the profile). */
    static List<String> notSelfEditableChanges(User before, User after) {
        return NOT_SELF_EDITABLE.entrySet().stream()
                .filter(e -> !Objects.equals(e.getValue().apply(before), e.getValue().apply(after)))
                .map(Map.Entry::getKey)
                .toList();
    }

    /** Length of {@code s_iam.user.firstname/lastname} (VARCHAR(255)) and of Keycloak (validator {@code length}). */
    static final int NAME_MAX_LENGTH = 255;

    /**
     * First and last name CHANGED by the patch, validated BEFORE any write (security review of #1035, 2026-12-06):
     * over
     * 255 characters, the database refused (500) or Keycloak refused AFTER the database — local record and account
     * diverging; a control character (newline…) went into emails, webhook cards and logs.
     * Only changed fields are judged: an old non-conforming record remains editable for the rest.
     */
    static Optional<Error> invalidProfile(User before, User after) {
        return Stream.of(
                        nameProblem("firstname", before.getFirstname(), after.getFirstname()),
                        nameProblem("lastname", before.getLastname(), after.getLastname()))
                .flatMap(Optional::stream)
                .findFirst();
    }

    private static Optional<Error> nameProblem(String field, String before, String after) {
        if (after == null || Objects.equals(before, after)) {
            return Optional.empty();
        }
        if (after.codePointCount(0, after.length()) > NAME_MAX_LENGTH) {
            return Optional.of(StandardErrorCodes.USER_FIELD_INVALID.getError(field, "more than " + NAME_MAX_LENGTH + " characters"));
        }
        if (after.codePoints().anyMatch(Character::isISOControl)) {
            return Optional.of(StandardErrorCodes.USER_FIELD_INVALID.getError(field, "control character"));
        }
        return Optional.empty();
    }

    /**
     * One's own record, within the allowlist: Keycloak FIRST (a refusal by the identity server leaves nothing
     * written in the database), then a TARGETED UPDATE of the profile fields only
     * ({@link LocalUserRepositoryAdapter#updateProfile}). Rewriting the whole row, read at the start of the request,
     * erased a lock set in the meantime by an administrator (security review of #1035).
     */
    private Mono<User> writeOwnProfile(Tenant tenant, User newUser) {
        newUser.setUpdated(this.instantFactory.now());
        Mono<User> remote = newUser.getRemoteUserId() != null && !newUser.getRemoteUserId().isEmpty()
                ? Mono.defer(() -> this.remoteUserRegistryAdapter.updateUser(tenant, newUser))
                : Mono.just(newUser);
        return remote.then(Mono.defer(() -> this.localUserRepositoryAdapter.updateProfile(tenant, newUser)));
    }

    private Function<User, User> anon() {
        return user -> {
            user.setPassword("***************");
            return user;
        };
    }

    @Override
    public Mono<User> updateUser(Tenant tenant, User oldUser, User newUser) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .flatMap(a -> {
                    InternalAuthentication authentication = (InternalAuthentication) a;
                    log.info("Update user {}/{} for tenant {}/{}", oldUser.getUsername(), oldUser.getId(), tenant.getName(), tenant.getId());
                    if (AuthenticationType.USER.equals(authentication.getType())) {
                        if (authentication.getUser().getId().equals(oldUser.getId()) && authentication.getUser().getId().equals(newUser.getId())) {
                            Optional<Error> invalid = invalidProfile(oldUser, newUser);
                            if (invalid.isPresent()) {
                                return Mono.error(new InternalException(invalid.get()));
                            }
                            Mono<User> write = Mono.defer(() -> this.localUserRepositoryAdapter.updateUser(tenant, newUser)
                                    .flatMap(user -> {
                                        if (user.getRemoteUserId() != null && !user.getRemoteUserId().isEmpty()) {
                                            return this.remoteUserRegistryAdapter.updateUser(tenant, user);
                                        } else {
                                            return Mono.just(user);
                                        }
                                    }));
                            // Security review of 2026-12-06: this branch wrote the WHOLE patch without a permission — a
                            // locked user could unlock themselves (`replace /locked false`), change their login
                            // name, their email (keys of SCIM adoption), their origin, their SCIM marks. Oneself:
                            // the ALLOWLIST only; any other changed field requires /user/edit, otherwise explicit 403, before
                            // any write (neither database nor Keycloak).
                            List<String> outside = notSelfEditableChanges(oldUser, newUser);
                            if (outside.isEmpty()) {
                                return writeOwnProfile(tenant, newUser);
                            }
                            Mono<User> guarded = this.administrators.protectUser(tenant, oldUser.getId(), write);
                            return this.rbacService.hasPermission(tenant, CommonActions.USER, oldUser.getId(), CommonActions.USER_EDIT)
                                    .flatMap(allowed -> allowed ? guarded
                                            : Mono.error(new ForbiddenException(StandardErrorCodes.USER_FIELD_NOT_SELF_EDITABLE.getError(String.join(", ", outside)))));
                        } else {
                            Mono<User> write = Mono.defer(() -> this.localUserRepositoryAdapter.updateUser(tenant, newUser)
                                    .flatMap(user -> {
                                        if (user.getRemoteUserId() != null && !user.getRemoteUserId().isEmpty()) {
                                            return this.remoteUserRegistryAdapter.updateUser(tenant, user);
                                        } else {
                                            return Mono.just(user);
                                        }
                                    }));
                            return this.rbacService.doIfPermission(tenant, CommonActions.USER, oldUser.getId(), CommonActions.USER_EDIT,
                                    Mono.defer(() -> invalidProfile(oldUser, newUser)
                                            .<Mono<User>>map(error -> Mono.error(new InternalException(error)))
                                            .orElseGet(() -> notSelfEditableChanges(oldUser, newUser).isEmpty()
                                                    ? write : this.administrators.protectUser(tenant, oldUser.getId(), write))));
                        }
                    }
                    return Mono.error(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException());
                })
                .map(anon());
    }

    @Override
    public Mono<User> findUserByRemoteUserId(Tenant tenant, String remoteUserId) {
        return this.localUserRepositoryAdapter.findUserByRemoteUserId(tenant, remoteUserId)
                .switchIfEmpty(
                        Mono.defer(() -> getAlternate(tenant, remoteUserId)))
                .map(anon());
    }

    private Mono<User> getAlternate(Tenant tenant, String remoteUserId) {
        log.info("Can not find remote user {} for tenant {}/{}, create a new one", remoteUserId, tenant.getName(), tenant.getId());
        return this.remoteUserRegistryAdapter.findUser(tenant, remoteUserId)
                .flatMap(u -> {
                    u.setId(UUID.randomUUID().toString());
                    log.info("Create a new user from keycloak for tenant {}/{}", tenant.getName(), tenant.getId());
                    return this.localUserRepositoryAdapter.createUser(tenant, u);
                });
    }

    @Override
    public Mono<User> findUserByUsername(Tenant tenant, String username) {
        return this.localUserRepositoryAdapter.findUserByUsername(tenant, username)
                .map(anon());
    }

    @Override
    public Mono<User> createUser(Tenant tenant, User user) {
        Instant now = this.instantFactory.now();
        user.setUpdated(now);
        user.setCreated(now);
        user.setId(UUID.randomUUID().toString());
        log.info("Create user {}/{} for tenant {}/{}", user.getUsername(), user.getId(), tenant.getName(), tenant.getId());
        // TODO Transaction

        // Audit of 2026-10-03: no permission was checked. /user/create on the tenant.
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.USER_CREATE,
                Mono.defer(() -> this.remoteUserRegistryAdapter.createUser(tenant, user)
                .onErrorStop()
                // Mono.defer: the R2DBC adapter may throw BEFORE returning its Mono (`bind(name, null)` on a
                // NOT NULL column, `firstname` omitted, optional in the contract). Without it, the error left the
                // flatMap without going through the compensation: orphaned Keycloak user (measured on 2026-10-29).
                .flatMap(remoteUser -> Mono.defer(() -> this.localUserRepositoryAdapter.createUser(tenant, remoteUser))
                        // Same defect as TenantManager (J2 §4bis no. 5): `onErrorContinue` called
                        // deleteUser without subscribing to the Mono, so the Keycloak user was left
                        // orphaned when the database row failed. We subscribe, AND propagate again.
                        .onErrorResume(error -> {
                            log.error("Local user {} could not be saved for tenant {}/{}: removing it from Keycloak",
                                    user.getUsername(), tenant.getName(), tenant.getId(), error);
                            return this.remoteUserRegistryAdapter.deleteUser(tenant, remoteUser)
                                    .onErrorResume(cleanup -> {
                                        log.error("Remote user {} could not be removed: it is orphaned", user.getUsername(), cleanup);
                                        return Mono.empty();
                                    })
                                    .then(Mono.error(error));
                        }))
                .map(anon())));
    }

    @Override
    public Mono<User> deleteUserById(Tenant tenant, String id) {
        // Audit of 2026-10-03: NO permission was checked — any user of the tenant could delete
        // any account, Keycloak included. /user/delete on the user; the Tenant
        // Administrator (/*) and the Tenant Privileged (/user/*) carry it in the catalog.
        return this.localUserRepositoryAdapter.findUserById(tenant, id)
                .flatMap(user -> this.rbacService.doIfPermission(tenant, CommonActions.USER, user.getId(), CommonActions.USER_DELETE,
                        this.administrators.protectUser(tenant, user.getId(), Mono.defer(() -> {
                            log.info("Delete user {}/{} for tenant {}/{}", user.getUsername(), user.getId(), tenant.getName(), tenant.getId());
                            if (user.isLocked()) {
                                return Mono.error(StandardErrorCodes.USER_LOCKED.wrapAsException(id));
                            }
                            return this.remoteUserRegistryAdapter.deleteUser(tenant, user)
                                    .then(this.localUserRepositoryAdapter.deleteUserById(tenant, id))
                                    // Debt 17: their assignments, AFTER the deletion.
                                    .then(Mono.defer(() -> this.rbacService.forgetPrincipal(tenant, "user", user.getId())))
                                    .thenReturn(user);
                        }))))
                .map(anon());
    }
}

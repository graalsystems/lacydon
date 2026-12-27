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

import graal.systems.security.audit.AuditTrail;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.ResourceGrant;
import graal.systems.security.rbac.Scope;
import graal.systems.core.*;
import graal.systems.core.date.InstantFactory;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.iam.adapter.HeldPermission;
import graal.systems.iam.adapter.LocalApplicationRepositoryAdapter;
import graal.systems.iam.adapter.LocalGroupRepositoryAdapter;
import graal.systems.iam.adapter.LocalIdentityRepositoryAdapter;
import graal.systems.iam.adapter.LocalUserRepositoryAdapter;
import graal.systems.iam.adapter.RoleRepositoryAdapter;
import graal.systems.iam.port.RoleManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class RoleManager implements RoleManagerInputPort {

    /**
     * The PUBLIC clients of a tenant realm (console, CLI of lot KG2b): their {@code azp} is that of all the
     * users of the realm, so a {@code client/<id>} assignment would apply to each of them (security review of
     * 2026-11-09).
     */
    @lombok.Setter
    @org.springframework.beans.factory.annotation.Value("${keycloak.cli-client-id:graal-cli}")
    private String cliClientId;

    @lombok.Setter
    @org.springframework.beans.factory.annotation.Value("${keycloak.ui-client-id:graal-ui}")
    private String uiClientId;

    private final RoleRepositoryAdapter roleRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final RbacService rbacService;
    private final LocalUserRepositoryAdapter localUserRepositoryAdapter;
    private final LocalGroupRepositoryAdapter localGroupRepositoryAdapter;
    private final LocalIdentityRepositoryAdapter localIdentityRepositoryAdapter;
    private final LocalApplicationRepositoryAdapter localApplicationRepositoryAdapter;
    private final graal.systems.iam.adapter.ResourceRegistryAdapter resourceRegistryAdapter;
    /**
     * F8.8 (2026-10-11): assigning or removing the Tenant Administrator role resynchronizes the
     * accounts subject to two-factor authentication ({@code ADMINS}), without being awaited or making the write
     * fail.
     */
    @lombok.Setter(onMethod_ = @Autowired(required = false))
    private graal.systems.iam.port.MfaPolicyManagerInputPort mfaPolicyManager;

    static final String TENANT_ADMINISTRATOR = "0000-0000-0000-0001";

    static final int MAX_EXPIRY_YEARS = 5;

    /** ADR 0134: an end date is in the future, and near enough for someone to still know why it is there. */
    private Mono<Void> validExpiry(RoleAssignment assignment) {
        Instant end = assignment.getExpiresAt();
        if (end == null) {
            return Mono.empty();
        }
        Instant now = this.instantFactory.now();
        if (!end.isAfter(now) || end.isAfter(now.atOffset(ZoneOffset.UTC).plusYears(MAX_EXPIRY_YEARS).toInstant())) {
            return Mono.error(StandardErrorCodes.ASSIGNMENT_EXPIRY_INVALID.wrapAsException(String.valueOf(MAX_EXPIRY_YEARS)));
        }
        return Mono.empty();
    }

    /**
     * The end date of an administrator must not leave the tenant without one once it has passed: another
     * permanent administrator has to remain. Checked under a lock, or two such grants would each count on
     * the other.
     */
    private Mono<Void> keepsAnAdministrator(Tenant tenant, RoleAssignment assignment) {
        if (assignment.getExpiresAt() == null || !TENANT_ADMINISTRATOR.equals(assignment.getRoleId())
                || !CommonActions.TENANT.equals(assignment.getResourceType()) || !tenant.getId().equals(assignment.getResourceId())) {
            return Mono.empty();
        }
        return this.roleRepositoryAdapter.lockAdministrators(tenant)
                .then(Mono.defer(() -> this.roleRepositoryAdapter.hasPermanentAdministratorBesides(tenant,
                        assignment.getPrincipalType(), assignment.getPrincipalId())))
                .flatMap(kept -> kept ? Mono.empty()
                        : Mono.error(StandardErrorCodes.ASSIGNMENT_LAST_ADMINISTRATOR.wrapAsException()));
    }

    private void resyncMfaIfAdministrator(Tenant tenant, RoleAssignment assignment) {
        if (this.mfaPolicyManager != null && assignment != null && TENANT_ADMINISTRATOR.equals(assignment.getRoleId())) {
            this.mfaPolicyManager.resyncAdministrators(tenant).subscribe();
        }
    }

    /** How many ids one statement reads. */
    private static final int PRINCIPALS_PER_READ = 500;

    /** The principals the assignments of a list name, by kind, then by id. */
    private record Principals(Map<String, User> users, Map<String, Group> groups, Map<String, Identity> identities,
                              Map<String, Application> applications) {
    }

    /**
     * Adds its principal to each line, in the order of the list; a line whose principal no longer exists is left out.
     * The principals are read by sets of ids, one statement after the other: one per assignment took a minute on
     * thousands of them. Lines of one principal share its instance: nothing may modify it per line.
     */
    private Flux<RoleAndPrincipalAndAssignment> withPrincipals(Tenant tenant, List<RoleAndAssignment> lines) {
        return readInSlices(principalIds(lines, "user"), ids -> this.localUserRepositoryAdapter.findUsersByIds(tenant, ids), User::getId)
                .flatMap(users -> readInSlices(principalIds(lines, "group"), ids -> this.localGroupRepositoryAdapter.findGroupsByIds(tenant, ids), Group::getId)
                        .flatMap(groups -> readInSlices(principalIds(lines, "identity", AbstractRbacService.PRINCIPAL_TYPE_CLIENT),
                                ids -> this.localIdentityRepositoryAdapter.findIdentitiesByIds(tenant, ids).map(RoleManager::withoutSecret), Identity::getId)
                                // an application is only looked for under a `client` that is no identity
                                .flatMap(identities -> readInSlices(
                                        principalIds(lines, AbstractRbacService.PRINCIPAL_TYPE_CLIENT).stream().filter(id -> !identities.containsKey(id)).toList(),
                                        ids -> this.localApplicationRepositoryAdapter.findApplicationsByIds(tenant, ids), Application::getId)
                                        .map(applications -> new Principals(users, groups, identities, applications)))))
                .flatMapMany(principals -> Flux.fromIterable(lines).<RoleAndPrincipalAndAssignment>handle((r, sink) -> {
                    Object principal = principalOf(principals, r.getAssignment());
                    if (principal != null) {
                        sink.next(new RoleAndPrincipalAndAssignment(r.getRole(), r.getAssignment(), principal));
                    }
                }));
    }

    /** The distinct principal ids of the lines of these types. */
    private static List<String> principalIds(List<RoleAndAssignment> lines, String... types) {
        return lines.stream()
                .map(RoleAndAssignment::getAssignment)
                .filter(a -> Arrays.stream(types).anyMatch(type -> type.equalsIgnoreCase(a.getPrincipalType())))
                .map(RoleAssignment::getPrincipalId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
    }

    /** {@code concatMap}: a slice is read once the previous one is complete, on the one connection of the transaction. */
    private static <T> Mono<Map<String, T>> readInSlices(List<String> ids, Function<List<String>, Flux<T>> read,
                                                        Function<T, String> idOf) {
        return Flux.fromIterable(ids).buffer(PRINCIPALS_PER_READ).concatMap(read).collectMap(idOf);
    }

    /**
     * The principal of an assignment, for lists. Workstream 11 (2026-09-25): an assignment
     * {@code principal_type = 'client'} — the one an MCP agent receives since the S3 RBAC
     * fix — made the WHOLE list fail with {@code 400 UNKNOWN} ("Unknown principal type client").
     * A machine token is an Identity ({@code POST /identities}, its id is the {@code clientId}),
     * an Application ({@code POST /applications}), or a client set up by hand in Keycloak:
     * in the last case the id is returned as is rather than breaking the list.
     * The secret of an Identity is never returned here.
     */
    private static Object principalOf(Principals principals, RoleAssignment assignment) {
        String type = assignment.getPrincipalType();
        String id = assignment.getPrincipalId();
        if ("identity".equalsIgnoreCase(type)) {
            return principals.identities().get(id);
        } else if ("user".equalsIgnoreCase(type)) {
            return principals.users().get(id);
        } else if ("group".equalsIgnoreCase(type)) {
            return principals.groups().get(id);
        } else if (AbstractRbacService.PRINCIPAL_TYPE_CLIENT.equalsIgnoreCase(type)) {
            Object known = principals.identities().containsKey(id) ? principals.identities().get(id) : principals.applications().get(id);
            // `principal_id` is nullable: such a line names nobody
            return known != null || id == null ? known : Map.of("id", id, "type", AbstractRbacService.PRINCIPAL_TYPE_CLIENT);
        }
        // An unknown principal type (`device`, or a value set by hand in the database) must not
        // bring down the COLLECTION: the console shows an assignments screen, and a row
        // that cannot be described is better than a 400 on the whole screen. Measured in workstream 13
        // (docs/handoff/J3-13.md §2): `GET /assignments` returned 400 UNKNOWN as soon as a `client`
        // principal was present — that is, as soon as an MCP agent had permissions, hence in the
        // very setting of act 7b. We log and return the bare id.
        log.warn("Unknown principal type {} on assignment {} ({}/{}): rendered as a bare identifier",
                type, assignment.getId(), assignment.getResourceType(), assignment.getResourceId());
        return Map.of("id", String.valueOf(id), "type", String.valueOf(type));
    }

    private static Identity withoutSecret(Identity identity) {
        identity.setSecret(null);
        return identity;
    }

    @Override
    public Mono<Boolean> hasPermission(Tenant tenant, String permission, String resourceType, String resourceId) {
        // The answer of the enforcement itself (groups, wildcards, platform administrator): it cannot diverge from it.
        return this.rbacService.hasPermission(tenant, Scope.of(resourceType, resourceId, permission));
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Role> findRoles(Tenant tenant) {
        return this.roleRepositoryAdapter.findRoles(tenant);
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Role> findRoleById(Tenant tenant, String id) {
        return this.roleRepositoryAdapter.findRoleById(tenant, id);
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<Role> createRole(Tenant tenant, Role role) {
        return doIfRoleWriter(tenant, CommonActions.ROLE_CREATE, Mono.defer(() -> {
            List<String> permissions = role.getPermissions() == null ? List.of() : role.getPermissions().stream().distinct().toList();
            role.setPermissions(permissions);
            return mayGive(tenant, permissions)
                    .then(Mono.defer(() -> internalCreateRole(tenant, role)))
                    .delayUntil(created -> addPermissions(tenant, created, permissions));
        }));
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<List<String>> replacePermissionsForRole(Tenant tenant, String roleId, Mono<List<String>> body) {
        return doIfRoleWriter(tenant, CommonActions.ROLE_WRITE, this.roleRepositoryAdapter.findRoleById(tenant, roleId)
                .switchIfEmpty(Mono.error(() -> new NothingWrittenException(StandardErrorCodes.ROLE_NOT_FOUND.getError(roleId))))
                .filter(role -> "custom".equalsIgnoreCase(role.getType()))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.ROLE_READ_ONLY.wrapAsException(roleId)))
                .flatMap(role -> body
                        .switchIfEmpty(Mono.error(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("permissions")))
                        .map(list -> list.stream().distinct().toList())
                        .flatMap(permissions -> mayGive(tenant, permissions)
                                // The role row first: its lock makes two replacements of one role follow each other.
                                .then(Mono.defer(() -> this.roleRepositoryAdapter.touchRole(tenant, role, this.instantFactory.now())))
                                .then(Mono.defer(() -> this.roleRepositoryAdapter.deletePermissionByRole(tenant, role)))
                                .then(Mono.defer(() -> addPermissions(tenant, role, permissions)))
                                .thenReturn(permissions))));
    }

    @Override
    public Flux<String> findPermissionCatalogue(Tenant tenant) {
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN,
                Flux.fromIterable(PermissionCatalogue.permissions()));
    }

    /** Writing a role changes what its holders may do: /tenant/admin on top of the role permission. */
    private <T> Mono<T> doIfRoleWriter(Tenant tenant, String permission, Mono<T> write) {
        return this.rbacService.doIfAllPermissions(tenant, List.of(
                Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN),
                Scope.of(CommonActions.TENANT, tenant.getId(), permission)), write);
    }

    /** Every permission is one of the catalogue, and one the author holds on the tenant themselves. */
    private Mono<Void> mayGive(Tenant tenant, List<String> permissions) {
        for (String permission : permissions) {
            if (permission == null || !PermissionCatalogue.permissions().contains(permission)) {
                return Mono.error(StandardErrorCodes.UNKNOWN_PERMISSION.wrapAsException(String.valueOf(permission)));
            }
        }
        // One at a time: the transaction holds one connection.
        return Flux.fromIterable(permissions)
                .concatMap(permission -> this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), permission,
                        Mono.just(permission)))
                .then();
    }

    private Mono<Void> addPermissions(Tenant tenant, Role role, List<String> permissions) {
        return Flux.fromIterable(permissions)
                .concatMap(permission -> this.roleRepositoryAdapter.addPermissionForRole(tenant, role, permission))
                .then();
    }

    private Mono<Role> internalCreateRole(Tenant tenant, Role role) {
        Instant now = this.instantFactory.now();
        role.setUpdated(now);
        role.setCreated(now);
        role.setType("custom");
        return this.roleRepositoryAdapter.createRole(tenant, role);
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<String> findPermissionsForRole(Tenant tenant, Role role) {
        return this.roleRepositoryAdapter.findPermissionsForRole(tenant, role);
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<Role> deleteRoleById(Tenant tenant, String id) {
        return this.roleRepositoryAdapter.findRoleById(tenant, id)
                .flatMap(role -> {
                            if ("internal".equalsIgnoreCase(role.getType())) {
                                return Mono.error(StandardErrorCodes.INTERNAL_ROLE.wrapAsException());
                            }
                            return
                                    this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.ROLE_DELETE,
                                            // The role first: if it does not belong to the tenant, nothing else is touched.
                                            this.roleRepositoryAdapter.deleteRole(tenant, role)
                                                    .then(this.roleRepositoryAdapter.deleteRoleAssignmentByRole(tenant, role))
                                                    .then(this.roleRepositoryAdapter.deletePermissionByRole(tenant, role))
                                                    .thenReturn(role)
                                    );
                        }
                );
    }

    /**
     * The assigned resource exists in the tenant (2026-10-06, the old {@code TODO check resource existence}
     * of {@code RoleAssignmentHandler}). Before, a Tenant Administrator — or the platform token —
     * could set an assignment on any id: a dead row, or a permission set in advance
     * on a resource to come. 400 {@code RESOURCE_NOT_FOUND}, like {@code ROLE_NOT_FOUND}: it is the
     * BODY that designates a missing object, not the URL. Checked AFTER the permission to share: a caller without
     * {@code /<type>/grant} learns nothing about existence (RightBeforeValidationTest).
     */
    private Mono<Boolean> existingResource(Tenant tenant, RoleAssignment assignment) {
        return this.resourceRegistryAdapter.exists(tenant, assignment.getResourceType(), assignment.getResourceId())
                .filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.RESOURCE_NOT_FOUND.wrapAsException(
                        assignment.getResourceType(), assignment.getResourceId())));
    }

    /** The fields without which an assignment designates nothing: 400 MISSING_PARAMETER which names them. */
    private static Mono<Void> complete(RoleAssignment assignment) {
        Map<String, String> fields = new java.util.LinkedHashMap<>();
        fields.put("role_id", assignment.getRoleId());
        fields.put("principal_type", assignment.getPrincipalType());
        fields.put("principal_id", assignment.getPrincipalId());
        fields.put("resource_type", assignment.getResourceType());
        fields.put("resource_id", assignment.getResourceId());
        for (Map.Entry<String, String> field : fields.entrySet()) {
            if (field.getValue() == null || field.getValue().isBlank()) {
                return Mono.error(SharedErrorCodes.MISSING_PARAMETER.wrapAsException(field.getKey()));
            }
        }
        return Mono.empty();
    }

    /**
     * The role exists and is visible, the resource exists, {@code within} the rights of the caller: only then the
     * write.
     */
    private Mono<RoleAssignment> checkedCreation(Tenant tenant, RoleAssignment assignment,
                                                 Function<Role, Mono<Void>> within) {
        if ("client".equalsIgnoreCase(assignment.getPrincipalType()) && assignment.getPrincipalId() != null
                && (assignment.getPrincipalId().equals(this.cliClientId) || assignment.getPrincipalId().equals(this.uiClientId))) {
            return Mono.error(StandardErrorCodes.ASSIGNMENT_PRINCIPAL_RESERVED.wrapAsException(assignment.getPrincipalId()));
        }
        return validExpiry(assignment)
                .then(visibleRole(tenant, assignment))
                .flatMap(role -> existingResource(tenant, assignment).then(within.apply(role)))
                .then(keepsAnAdministrator(tenant, assignment))
                .then(Mono.defer(() -> this.roleRepositoryAdapter.createRoleAssignment(tenant, assignment)));
    }

    /** The assigned role exists AND is visible to the tenant (the platform's, or its own): never that of another. */
    private Mono<Role> visibleRole(Tenant tenant, RoleAssignment assignment) {
        return this.roleRepositoryAdapter.findRoleById(tenant, assignment.getRoleId())
                .switchIfEmpty(Mono.error(StandardErrorCodes.ROLE_NOT_FOUND.wrapAsException(assignment.getRoleId())));
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<RoleAssignment> createRoleAssignment(Tenant tenant, RoleAssignment assignment) {
        assignment.setCreated(this.instantFactory.now());
        assignment.setUpdated(this.instantFactory.now());
        assignment.setExpired(null);
        if (assignment.getExpiresAt() != null) {
            // The precision of the column, so that the answer is what a later read returns.
            assignment.setExpiresAt(assignment.getExpiresAt().truncatedTo(ChronoUnit.MICROS));
        }
        return complete(assignment).then(ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .flatMap(a -> {
                    InternalAuthentication authentication = (InternalAuthentication) a;

                    // Grant if from another API (internal client)
                    if (AuthenticationType.CLIENT.equals(authentication.getType())) {
                        // The PLATFORM machine token only (role platform-admin, 2026-10-03). Before, ANY
                        // client token of the admin realm — an Application or a job identity of the graal-admin
                        // tenant — could assign any role on any resource.
                        return this.rbacService.isPlatformAdministrator().flatMap(platform -> platform
                                ? checkedCreation(tenant, assignment, role -> Mono.empty())
                                : Mono.<RoleAssignment>error(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException()));
                        // If authentication from user, grant if user has action /<<resource type>>/grant
                    } else if (AuthenticationType.USER.equals(authentication.getType())) {
                        return ifMayShare(tenant, assignment.getResourceType(), assignment.getResourceId(),
                                Mono.defer(() -> checkedCreation(tenant, assignment, role -> Mono.empty())),
                                held -> checkedCreation(tenant, assignment, role -> mayGiveRole(tenant, role, assignment, held)
                                        .flatMap(permissions -> notOutliving(assignment, permissions, held)))
                        );
                    }
                    return Mono.<RoleAssignment>error(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException());
                }))
                .doOnSuccess(created -> resyncMfaIfAdministrator(tenant, created));
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<Void> deleteRoleAssignment(Tenant tenant, RoleAssignment assignment) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .flatMap(a -> {
                    InternalAuthentication authentication = (InternalAuthentication) a;

                    // Change grant if from another API (internal client)
                    if (AuthenticationType.CLIENT.equals(authentication.getType())) {
                        // Same rule as creation: the PLATFORM machine token only (2026-10-03).
                        return this.rbacService.isPlatformAdministrator().flatMap(platform -> platform
                                ? this.roleRepositoryAdapter.deleteRoleAssignment(tenant, assignment)
                                : Mono.<Void>error(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException()));
                        // If authentication from user:
                        // - can not change inherited roles // TODO
                        // - change grant if user has action /<<resource type>>/grant
                    } else if (AuthenticationType.USER.equals(authentication.getType())) {
                        Mono<Void> delete = Mono.defer(() -> this.roleRepositoryAdapter.deleteRoleAssignment(tenant, assignment));
                        // No condition on time: removing gives nothing to anyone.
                        return ifMayShare(tenant, assignment.getResourceType(), assignment.getResourceId(), delete,
                                held -> visibleRole(tenant, assignment)
                                        .flatMap(role -> mayGiveRole(tenant, role, assignment, held))
                                        .then(delete));
                    }
                    return Mono.error(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException());
                }).then()
                .doOnSuccess(done -> resyncMfaIfAdministrator(tenant, assignment));
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<String> findPermissionsForPrincipalAndResource(Tenant tenant, String principalType, String principalId, String resourceType, String resourceId) {
        // Asked about THEMSELVES, the caller gets what the enforcement would grant them, groups included and, for a
        // catalog table, what is held above it (ADR 0131), and for what a project contains, what the checks accept
        // from that project (ProjectHeldPermissions); about another principal, its own assignments alone, and only
        // for whoever sees the assignments of the resource (GET /assignments): see heldByAnother.
        return isSelf(principalType, principalId).flatMapMany(self -> self
                ? this.resourceRegistryAdapter.ancestors(tenant, resourceType, resourceId)
                        .startWith(resourceId)
                        // Read in full first: no cursor stays open while the assignments are read.
                        .collectList()
                        .flatMapIterable(ids -> ids)
                        .concatMap(id -> this.rbacService.effectivePermissions(tenant, principalType, principalId, resourceType, id))
                        .concatWith(throughProject(tenant, resourceType, resourceId))
                        .distinct()
                : ifMaySeeAssignments(tenant, resourceType, resourceId,
                        heldByAnother(tenant, principalType, principalId, resourceType, resourceId)));
    }

    /**
     * What another principal holds on the resource itself. What it holds on the tenant applies to the resource too, but
     * it is told to /tenant/admin only: to share one project is not to learn who administers the organization.
     */
    private Flux<String> heldByAnother(Tenant tenant, String principalType, String principalId, String resourceType, String resourceId) {
        return this.rbacService.hasPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN)
                .flatMapMany(administrator -> administrator
                        ? this.roleRepositoryAdapter.findPermissionsForPrincipalAndResource(tenant, principalType, principalId, resourceType, resourceId)
                        : this.roleRepositoryAdapter.findGrantsForPrincipal(tenant, principalType, principalId, resourceType)
                                .filter(grant -> resourceType.equals(grant.resourceType()) && resourceId.equals(grant.resourceId()))
                                .map(ResourceGrant::permission));
    }

    /** What the caller may do on this resource through its project, asked of the enforcement itself. */
    private Flux<String> throughProject(Tenant tenant, String resourceType, String resourceId) {
        return this.resourceRegistryAdapter.projectOf(tenant, resourceType, resourceId)
                .flatMapMany(projectId -> Flux.fromIterable(ProjectHeldPermissions.of(resourceType))
                        .concatMap(accepted -> this.rbacService
                                .hasPermission(tenant, accepted.check(resourceType, resourceId, projectId))
                                .filter(Boolean::booleanValue)
                                .map(granted -> accepted.told())));
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<RoleAndAssignment> findRolesAssignedForUser(Tenant tenant, User user) {
        return ifOwnOrAdministrator(tenant, isSelf("user", user.getId()),
                this.roleRepositoryAdapter.findRolesAssignedForUser(tenant, user));
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<RoleAndAssignment> findRolesAssignedForIdentity(Tenant tenant, Identity identity) {
        return ifOwnOrAdministrator(tenant, isSelf(AbstractRbacService.PRINCIPAL_TYPE_CLIENT, identity.getId()),
                this.roleRepositoryAdapter.findRolesAssignedForIdentity(tenant, identity));
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<RoleAndAssignment> findRolesAssignedForGroup(Tenant tenant, Group group) {
        return ifOwnOrAdministrator(tenant, isMemberOf(tenant, group),
                this.roleRepositoryAdapter.findRolesAssignedForGroup(tenant, group));
    }

    /**
     * What a principal holds is told to that principal (what a group holds, to its members) and to /tenant/admin: to
     * be allowed to read the record of an account is not to be told its rights. Whoever may share a resource reads who
     * holds what on it with GET /assignments. A refusal, not a shorter list: nobody could tell it from a full one.
     */
    private Flux<RoleAndAssignment> ifOwnOrAdministrator(Tenant tenant, Mono<Boolean> own, Flux<RoleAndAssignment> held) {
        return own.flatMapMany(mine -> mine ? held
                : this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN, held));
    }

    /** Is the caller a user who belongs to the group? */
    private Mono<Boolean> isMemberOf(Tenant tenant, Group group) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(a -> a instanceof InternalAuthentication internal && AuthenticationType.USER.equals(internal.getType())
                        && internal.getUser() != null && internal.getUser().getId() != null)
                .flatMap(a -> this.roleRepositoryAdapter.findGroupIdsForUser(tenant, ((InternalAuthentication) a).getUser().getId())
                        // Read in full: the cursor is closed before the roles are read on the same connection.
                        .collectList()
                        .map(groups -> groups.contains(group.getId())))
                .defaultIfEmpty(false);
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<RoleAndPrincipalAndAssignment> findRolesAssignedForResource(Tenant tenant, String type, String id) {
        // One transaction = ONE R2DBC connection. Two traps, measured on 2026-10-01/02 on
        // GET /assignments: (1) an unbounded flatMap piled one query per assignment onto it and
        // overflowed its queue ("request queue limit is exceeded", 500); (2) a direct concatMap
        // DEADLOCKED: the cursor over the assignments stays open on the connection while the
        // read of the principal waits for it (query suspended, never logged). Hence: read all
        // the assignments first (the cursor closes), then the principals, never two reads at once.
        // The permission map of a resource (2026-10-05, ReadsRequireAPermissionTest): any member could read it.
        // Now whoever may SHARE it (/<type>/grant, the rule of createRoleAssignment) or /tenant/admin sees it
        // whole; anyone else only sees THEIR OWN assignments in it.
        return canGrant(tenant, type, id).flatMapMany(all -> this.roleRepositoryAdapter.findRolesAssignedForResource(tenant, type, id)
                .collectList()
                .flatMapIterable(list -> list)
                .filterWhen(r -> all ? Mono.just(true) : isMine(r.getAssignment()))
                .collectList()
                .flatMapMany(lines -> withPrincipals(tenant, lines)));
    }

    /** /tenant/admin, or the permission to share the resource ({@code /<type>/grant} on it or on an ancestor). */
    private Mono<Boolean> canGrant(Tenant tenant, String type, String id) {
        return grantScopes(tenant, type, id).flatMap(scopes -> {
            List<Scope> any = new java.util.ArrayList<>(scopes);
            any.add(0, Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN));
            return this.rbacService.hasAnyPermissions(tenant, any)
                    .flatMap(may -> may ? Mono.just(true)
                            : heldByCallerWhoShares(tenant, type, scopes).hasElement());
        });
    }

    /**
     * {@code /<type>//grant} on the resource, then on what contains it (the owner of a layer shares its tables).
     * The doubled slash is matched by a wildcard over the type only: its holder gives any role, with no other
     * condition. Whoever holds {@code /<type>/grant} itself gives what they hold (ADR 0143).
     */
    private Mono<List<Scope>> grantScopes(Tenant tenant, String type, String id) {
        String grant = CommonActions.S + type + CommonActions.S + CommonActions.GRANT;
        return this.resourceRegistryAdapter.ancestors(tenant, type, id)
                .startWith(id)
                .map(resource -> Scope.of(type, resource, grant))
                .collectList();
    }

    private static String grantOf(String type) {
        return CommonActions.S + type + CommonActions.GRANT;
    }

    /**
     * What a calling user holds on the resource, on what contains it and on the tenant; empty when this does not
     * include the right to share. Users only: an application or an identity does not assign.
     */
    private Mono<List<HeldPermission>> heldByCallerWhoShares(Tenant tenant, String type, List<Scope> scopes) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(a -> a instanceof InternalAuthentication internal
                        && AuthenticationType.USER.equals(internal.getType()))
                .mapNotNull(a -> AbstractRbacService.principalIdOf((InternalAuthentication) a))
                .flatMap(userId -> this.roleRepositoryAdapter.findPermissionsHeldByUser(tenant, userId, type,
                        scopes.stream().map(Scope::getId).toList()).collectList())
                .filter(held -> SharingRights.holds(held, grantOf(type)));
    }

    /**
     * The work of a sharing write, under the permission to share: {@code work} for who holds a wildcard over the
     * type, {@code asHolder} for who holds {@code /<type>/grant}, given what they hold. The refusal of anyone else
     * names the resource asked for only: the ids of its ancestors are not the business of a caller who may not
     * share it.
     */
    private <T> Mono<T> ifMayShare(Tenant tenant, String type, String id, Mono<T> work,
                                   Function<List<HeldPermission>, Mono<T>> asHolder) {
        return grantScopes(tenant, type, id).flatMap(scopes -> {
            String grant = scopes.get(0).getPermission();
            return this.rbacService.hasAnyPermissions(tenant, scopes).flatMap(may -> may ? work
                    : heldByCallerWhoShares(tenant, type, scopes)
                            .map(Optional::of)
                            .defaultIfEmpty(Optional.empty())
                            .flatMap(held -> held.isPresent() ? asHolder.apply(held.get())
                                    : this.rbacService.doIfPermission(tenant, type, id, grant, work)));
        });
    }

    /**
     * Every permission of the role is one the caller holds there (ADR 0143); returns them. A role with no
     * permission is refused too: what it will carry is not known.
     */
    private Mono<List<String>> mayGiveRole(Tenant tenant, Role role, RoleAssignment assignment,
                                           List<HeldPermission> held) {
        return this.roleRepositoryAdapter.findPermissionsForRole(tenant, role).collectList().flatMap(permissions -> {
            List<String> missing = SharingRights.missing(permissions, held);
            if (!permissions.isEmpty() && missing.isEmpty()) {
                return Mono.just(permissions);
            }
            String why = permissions.isEmpty() ? "the role carries no permission"
                    : "the role also carries " + String.join(", ", missing);
            return refusedShare(assignment, missing.isEmpty() ? grantOf(assignment.getResourceType()) : missing.get(0),
                    StandardErrorCodes.SHARE_BEYOND_OWN_RIGHTS.getError(why));
        });
    }

    /** What is given does not outlive what the caller draws on (ADR 0143). */
    private Mono<Void> notOutliving(RoleAssignment assignment, List<String> permissions, List<HeldPermission> held) {
        String grant = grantOf(assignment.getResourceType());
        Instant limit = SharingRights.latestEnd(grant, permissions, held);
        if (limit == null || (assignment.getExpiresAt() != null && !assignment.getExpiresAt().isAfter(limit))) {
            return Mono.empty();
        }
        return refusedShare(assignment, grant, StandardErrorCodes.SHARE_BEYOND_OWN_END.getError(limit.toString()));
    }

    /** A 403, noted in the action log like the other refusals. */
    private static <T> Mono<T> refusedShare(RoleAssignment assignment, String permission, graal.systems.core.Error error) {
        return AuditTrail.markDenied(List.of(Scope.of(assignment.getResourceType(), assignment.getResourceId(), permission)))
                .then(Mono.error(() -> new ForbiddenException(error)));
    }

    /** What whoever may share the resource reads of it; the refusal names the resource asked for, never what contains it. */
    private <T> Flux<T> ifMaySeeAssignments(Tenant tenant, String type, String id, Flux<T> work) {
        return canGrant(tenant, type, id).flatMapMany(may -> may ? work : this.rbacService.doIfAnyPermissions(tenant, List.of(
                Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN),
                Scope.of(type, id, CommonActions.S + type + CommonActions.S + CommonActions.GRANT)), work));
    }

    /** Is the principal asked about the caller (user, or machine token under its client id)? */
    private static Mono<Boolean> isSelf(String principalType, String principalId) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .map(a -> a instanceof InternalAuthentication internal
                        && internal.getType().toString().toLowerCase(Locale.ROOT).equals(principalType)
                        && principalId.equals(AbstractRbacService.principalIdOf(internal)))
                .defaultIfEmpty(false);
    }

    /** Does the assignment concern the caller themselves (user)? */
    private static Mono<Boolean> isMine(RoleAssignment assignment) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .map(a -> a instanceof InternalAuthentication internal && internal.getUser() != null
                        && "user".equals(assignment.getPrincipalType())
                        && internal.getUser().getId() != null && internal.getUser().getId().equals(assignment.getPrincipalId()))
                .defaultIfEmpty(false);
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<RoleAndPrincipalAndAssignment> findRolesAssignment(Tenant tenant) {
        // One transaction = ONE R2DBC connection. Two traps, measured on 2026-10-01/02 on
        // GET /assignments: (1) an unbounded flatMap piled one query per assignment onto it and
        // overflowed its queue ("request queue limit is exceeded", 500); (2) a direct concatMap
        // DEADLOCKED: the cursor over the assignments stays open on the connection while the
        // read of the principal waits for it (query suspended, never logged). Hence: read all
        // the assignments first (the cursor closes), then the principals, never two reads at once.
        // ALL the tenant's assignments — who has which role on what — could be read by any member (2026-10-05).
        // /tenant/admin only; anyone else receives 403, and the console falls back on the assignments of the resources
        // they can see (listAssignments); their own remain readable through /me/roles.
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN,
                Flux.defer(() -> this.roleRepositoryAdapter.findRolesAssignment(tenant)
                        .collectList()
                        .flatMapMany(lines -> withPrincipals(tenant, lines))));
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<RoleAssignment> findRoleAssignmentById(Tenant tenant, String assignmentId) {
        // Their own, or that of a resource one may share (or /tenant/admin); otherwise not found (anti-oracle).
        return this.roleRepositoryAdapter.findRoleAssignmentById(tenant, assignmentId)
                .filterWhen(a -> isMine(a).flatMap(mine -> mine ? Mono.just(true) : canGrant(tenant, a.getResourceType(), a.getResourceId())));
    }
}

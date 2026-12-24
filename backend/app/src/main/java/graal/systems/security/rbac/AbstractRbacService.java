package graal.systems.security.rbac;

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

import graal.systems.core.*;
import graal.systems.security.audit.AuditTrail;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.util.Assert;
import org.springframework.util.ClassUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j(topic = "audit")
public abstract class AbstractRbacService implements RbacService {

    /**
     * Principal type of a machine token: an {@code s_iam.role_assignment} row whose
     * {@code principal_type = 'client'} and {@code principal_id} = the Keycloak {@code clientId}
     * (which is also the identifier of the "graal Application", see
     * {@code KeycloakRemoteApplicationRegistryAdapter#mapToClientRepresentation}).
     */
    public static final String PRINCIPAL_TYPE_CLIENT = "client";

    public static final String PRINCIPAL_TYPE_USER = "user";

    /** Assignment carried by a group: evaluated for each of its members (R2.1). */
    public static final String PRINCIPAL_TYPE_GROUP = "group";

    /**
     * The groups the user is a member of. None by default; {@code LocalRbacServiceImpl}
     * reads them from {@code s_iam.group_member}.
     */
    protected Flux<String> groupsOf(Tenant tenant, String userId) {
        return Flux.empty();
    }

    @Override
    public Flux<String> groupsOfUser(Tenant tenant, String userId) {
        return groupsReadInFull(tenant, userId);
    }

    /**
     * The groups, read in full before anything else is asked: inside a transaction everything goes through one
     * connection, and a query sent behind a list of more than 32 groups still open never came back.
     */
    private Flux<String> groupsReadInFull(Tenant tenant, String userId) {
        return groupsOf(tenant, userId).collectList().flatMapIterable(groups -> groups);
    }

    /**
     * Every permission a principal holds on the resources of one type, or on the tenant itself. None by default;
     * {@code LocalRbacServiceImpl} reads {@code s_iam.role_assignment}.
     */
    protected Flux<ResourceGrant> grantsOf(Tenant tenant, String principalType, String principalId, String resourceType) {
        return Flux.empty();
    }

    /**
     * The permission patterns of the assignments of ONE principal that apply to a resource: those on the resource
     * and those on the tenant. None by default; {@code LocalRbacServiceImpl} reads them from {@code s_iam}.
     */
    protected Flux<String> assignedPermissions(Tenant tenant, String principalType, String principalId,
                                               String resourceType, String resourceId) {
        return Flux.empty();
    }

    /**
     * What the groups of a user give on a resource, as {@link #assignedPermissions}. Asked group by group here;
     * {@code LocalRbacServiceImpl} reads all the groups in one statement.
     */
    protected Flux<String> permissionsThroughGroups(Tenant tenant, String userId, String resourceType, String resourceId) {
        return groupsReadInFull(tenant, userId)
                .concatMap(groupId -> assignedPermissions(tenant, PRINCIPAL_TYPE_GROUP, groupId, resourceType, resourceId));
    }

    /** What the groups of a user give on one type, as {@link #grantsOf}; same rule. */
    protected Flux<ResourceGrant> grantsThroughGroups(Tenant tenant, String userId, String resourceType) {
        return groupsReadInFull(tenant, userId)
                .concatMap(groupId -> grantsOf(tenant, PRINCIPAL_TYPE_GROUP, groupId, resourceType));
    }

    /** True if a group of the user gives {@code scope.permission}; same rule. */
    protected Mono<Boolean> grantedThroughGroups(Tenant tenant, Scope scope, String userId) {
        return groupsReadInFull(tenant, userId)
                .concatMap(groupId -> hasPermission(tenant, scope, PRINCIPAL_TYPE_GROUP, groupId))
                .any(granted -> granted);
    }

    @Override
    public Flux<String> effectivePermissions(Tenant tenant, String principalType, String principalId,
                                             String resourceType, String resourceId) {
        Flux<String> own = assignedPermissions(tenant, principalType, principalId, resourceType, resourceId);
        if (!PRINCIPAL_TYPE_USER.equals(principalType)) {
            return own.distinct();
        }
        return own.concatWith(permissionsThroughGroups(tenant, principalId, resourceType, resourceId))
                .distinct();
    }

    /**
     * Realm role required on the <strong>machine</strong> tokens of the platform realm ({@code admin})
     * for them to be treated as omnipotent internal calls. Empty = no role required
     * (legacy behavior). Realm contract: {@code dev/keycloak/README.md} §3.
     */
    @Setter
    @Value("${graal.security.rbac.admin-realm-role:platform-admin}")
    private String adminRealmRole = "platform-admin";

    @Override
    public <T> Mono<T> doIfPermission(Tenant tenant, String resourceType, String resourceId, String permission, Mono<T> mono) {
        return hasPermission(tenant, resourceType, resourceId, permission).flatMap(returnOrError(mono, Scope.of(resourceType, resourceId, permission)));
    }

    @Override
    public <T> Mono<T> doIfPermission(Tenant tenant, Scope scope, Mono<T> mono) {
        return hasPermission(tenant, scope).flatMap(returnOrError(mono, scope));
    }

    @Override
    public <T> Flux<T> doIfPermission(Tenant tenant, Scope scope, Flux<T> flux) {
        return hasPermission(tenant, scope).flatMapMany(returnOrError(flux, scope));
    }

    @Override
    public <T> Flux<T> doIfPermission(Tenant tenant, String resourceType, String resourceId, String permission, Flux<T> flux) {
        return hasPermission(tenant, resourceType, resourceId, permission).flatMapMany(returnOrError(flux, Scope.of(resourceType, resourceId, permission)));
    }

    @Override
    public <T> Mono<T> doIfPermission(Tenant tenant, Object target, String permission, Mono<T> mono) {
        Tuple2<String, String> t2 = extractTypeAndId(target);
        return hasPermission(tenant, target, permission).flatMap(returnOrError(mono, Scope.of(t2.getT1(), t2.getT2(), permission)));
    }

    @Override
    public <T> Mono<T> doIfPermission(Tenant tenant, Scope scope, String principalType, String principalId, Mono<T> mono) {
        return hasPermission(tenant, scope, principalType, principalId).flatMap(returnOrError(mono, scope));
    }

    @Override
    public <T> Mono<T> doIfAnyPermissions(Tenant tenant, List<Scope> scopes, Mono<T> mono) {
        return hasAnyPermissions(tenant, scopes)
                .flatMap(returnOrError(mono, scopes));
    }

    @Override
    public <T> Flux<T> doIfAnyPermissions(Tenant tenant, List<Scope> scopes, Flux<T> flux) {
        return hasAnyPermissions(tenant, scopes)
                .flatMapMany(returnOrError(flux, scopes));
    }

    @Override
    public <T> Mono<T> doIfAllPermissions(Tenant tenant, List<Scope> scopes, Mono<T> mono) {
        return Flux.fromIterable(scopes)
                .flatMap(s -> hasPermission(tenant, s))
                .all(r -> r)
                .flatMap(returnOrError(mono, scopes));
    }

    private <T> Function<Boolean, Flux<? extends T>> returnOrError(Flux<T> flux, Scope scope) {
        return returnOrError(flux, List.of(scope));
    }

    private <T> Function<Boolean, Mono<? extends T>> returnOrError(Mono<T> mono, Scope scope) {
        return returnOrError(mono, List.of(scope));
    }

    /**
     * The missing permissions, in clear text, in the 400 message.
     *
     * <p>The {@code joining()} was <strong>without a separator</strong>: two permissions came out glued
     * together — {@code "/run/create on project 30070f44…/run/create on job 76a8339c…"} —
     * and one read a single permission on a resource with an absurd name. The message announces "at one of
     * the following action": one must be able to count them.</p>
     */
    static String describe(List<Scope> scopes) {
        return scopes.stream()
                .map(scope -> "%s on %s %s".formatted(scope.getPermission(), scope.getType(), scope.getId()))
                .collect(Collectors.joining(", "));
    }

    private <T> Function<Boolean, Mono<? extends T>> returnOrError(Mono<T> mono, List<Scope> scopes) {
        // R2.4: the refusal is recorded in the request's audit log (AuditTrail) before the error.
        return b -> b ? mono : AuditTrail.markDenied(scopes)
                .then(Mono.<T>error(SharedErrorCodes.UNAUTHORIZED.wrapAsException(describe(scopes))));
    }

    private <T> Function<Boolean, Flux<? extends T>> returnOrError(Flux<T> flux, List<Scope> scopes) {
        return b -> b ? flux : AuditTrail.markDenied(scopes)
                .thenMany(Flux.<T>error(SharedErrorCodes.UNAUTHORIZED.wrapAsException(describe(scopes))));
    }

    @Override
    public Mono<Void> assignForCurrentUser(Tenant tenant, String roleId, String resourceType, String resourceId) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .flatMap(a -> {
                    InternalAuthentication authentication = (InternalAuthentication) a;
                    String principalType = principalType(authentication);
                    String principalId = principalId(authentication);
                    if (principalId == null) {
                        // Token without an identifiable subject: nobody to assign the role to. Before the
                        // RBAC fix, this line raised an NPE on getUser() for every machine
                        // token (CLIENT type, user == null).
                        log.warn("Can not assign role {} on {}/{}: no identifiable principal", roleId, resourceType, resourceId);
                        return Mono.error(SharedErrorCodes.UNAUTHORIZED.wrapAsException("assign " + roleId));
                    }
                    // Argument order: assign(tenant, ROLE, principalType, principalId, ...).
                    // The legacy passed (principalType, principalId, roleId) to a signature of
                    // (roleId, principalType, principalId): every automatic assignment created at
                    // the creation of a project, a bucket, an experiment... went into the database with
                    // role_id = "user", principal_type = <user id> and
                    // principal_id = "project-owner". Hence NOT FOUND by
                    // findPermissionsForPrincipalAndResource, which filters on principal_type /
                    // principal_id: the creator had no permission on what they had just created.
                    return assign(tenant, roleId, principalType, principalId, resourceType, resourceId);
                });
    }

    @Override
    public Mono<Boolean> hasAnyPermissions(Tenant tenant, List<Scope> scopes) {
        return Flux.fromIterable(scopes)
                .flatMap(s -> hasPermission(tenant, s))
                .any(r -> r);
    }

    @Override
    public Mono<Boolean> hasPermission(Tenant tenant, String resourceType, String resourceId, String permission) {
        return hasPermission(tenant, Scope.of(resourceType, resourceId, permission));
    }

    @Override
    public Mono<Boolean> hasPermission(Tenant tenant, Object target, String permission) {
        Tuple2<String, String> t2 = extractTypeAndId(target);
        return hasPermission(tenant, Scope.of(t2.getT1(), t2.getT2(), permission));
    }

    /**
     * Decides whether the authenticated subject has the {@code scope.permission} permission on
     * {@code scope.type}/{@code scope.id}.
     *
     * <h2>What changed (S3 fix, {@code docs/relaunch-plan.md} §2 "mandatory fixes")</h2>
     * <p>The legacy granted <strong>everything</strong> to any {@code CLIENT} type token
     * — a comment {@code // TODO check the permissions of the identity!!!!} followed by a
     * {@code return Mono.just(true)}. Concretely: any confidential client of a <em>tenant</em>
     * realm (an MCP agent, the workspaces' {@code proxy} client, any
     * client created by hand in Keycloak) was administrator of its tenant. It is
     * prerequisite no. 1 of the MCP act: without it, "governed agents" is false.</p>
     *
     * <p>From now on, three paths and three only:</p>
     * <ol>
     *   <li><strong>Platform administrator</strong> ({@code isAdmin}): granted. The flag
     *       is only set by {@code TenantBasedReactiveAuthenticationManagerResolver} after
     *       resolving the subject among the users of the {@code graal-admin} tenant.</li>
     *   <li><strong>Platform realm machine token</strong> ({@code iss} = .../realms/admin):
     *       granted, <em>if</em> the token carries the required realm role ({@code platform-admin} by
     *       default). These are the internal calls ({@code graal-internal}, {@code graal-seed}).</li>
     *   <li><strong>Everything else</strong> — including a machine token of a tenant realm — goes
     *       through the assignments in the database, exactly like a user. No assignment,
     *       no permission.</li>
     * </ol>
     *
     * <p>Note on "graal Applications" (R2.1, review of 2026-09-28): they NO LONGER inherit
     * the permissions of their creator. The resolver ignores the {@code user} claim that
     * their Keycloak clients carried; an Application is a {@code CLIENT} token, checked under
     * {@code ("client", azp)} — its own assignments, nothing else (case 3).</p>
     *
     * <p>A user also gets what is carried by the groups they are a member of
     * ({@link #groupsOf}).</p>
     */
    @Override
    public Mono<Boolean> hasPermission(Tenant tenant, Scope scope) {
        return
                ReactiveSecurityContextHolder.getContext()
                        .map(cs -> cs.getAuthentication())
                        .flatMap(a -> {
                            InternalAuthentication authentication = (InternalAuthentication) a;

                            if (authentication.isAdmin()) {
                                return Mono.just(true);
                            }

                            if (AuthenticationType.CLIENT.equals(authentication.getType())
                                    && isInternalPlatformToken(authentication)) {
                                return Mono.just(true);
                            }

                            String principalType = principalType(authentication);
                            String principalId = principalId(authentication);

                            if (principalId == null) {
                                log.warn("Denied '{}' on {}/{}: no identifiable principal on a {} token of tenant {}",
                                        scope.getPermission(), scope.getType(), scope.getId(), principalType, tenant.getId());
                                return Mono.just(false);
                            }

                            return this.hasPermission(tenant, scope, principalType, principalId)
                                    .flatMap(direct -> direct || !PRINCIPAL_TYPE_USER.equals(principalType)
                                            ? Mono.just(direct)
                                            // R2.1: an assignment to the GROUP applies to its members.
                                            : grantedThroughGroups(tenant, scope, principalId))
                                    .doOnNext(b -> {
                                if (log.isTraceEnabled()) {
                                    if (b) {
                                        log.trace("Principal {}/{} is granted '{}' on {}/{}", principalType, principalId, scope.getPermission(), scope.getType(), scope.getId());
                                    } else {
                                        log.trace("Principal {}/{} is denied '{}' on {}/{}", principalType, principalId, scope.getPermission(), scope.getType(), scope.getId());
                                    }
                                }
                            });
                        });
    }

    @Override
    public Mono<GrantedResources> grantedResources(Tenant tenant, String resourceType, String permission) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .flatMap(a -> {
                    InternalAuthentication authentication = (InternalAuthentication) a;
                    if (authentication.isAdmin()
                            || (AuthenticationType.CLIENT.equals(authentication.getType()) && isInternalPlatformToken(authentication))) {
                        return Mono.just(GrantedResources.ALL);
                    }
                    String principalId = principalId(authentication);
                    if (principalId == null) {
                        log.warn("Nothing granted for '{}' on {}: no identifiable principal in tenant {}",
                                permission, resourceType, tenant.getId());
                        return Mono.just(GrantedResources.NONE);
                    }
                    return grantedResources(tenant, resourceType, permission, principalType(authentication), principalId);
                });
    }

    @Override
    public Mono<GrantedResources> grantedResources(Tenant tenant, String resourceType, String permission,
                                                   String principalType, String principalId) {
        Flux<ResourceGrant> own = grantsOf(tenant, principalType, principalId, resourceType);
        Flux<ResourceGrant> inherited = PRINCIPAL_TYPE_USER.equals(principalType)
                ? grantsThroughGroups(tenant, principalId, resourceType)
                : Flux.empty();
        return own.concatWith(inherited)
                .filter(grant -> checkPermissions(permission, List.of(grant.permission())))
                .collectList()
                // By type only, as hasPermission: the query bounds the id of a `tenant` assignment to this tenant.
                .map(grants -> grants.stream().anyMatch(g -> "tenant".equals(g.resourceType()))
                        ? GrantedResources.ALL
                        : GrantedResources.of(grants.stream().map(ResourceGrant::resourceId).collect(Collectors.toSet())));
    }

    @Override
    public Mono<Boolean> isPlatformAdministrator() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .map(a -> a instanceof InternalAuthentication authentication
                        && (authentication.isAdmin()
                        || (AuthenticationType.CLIENT.equals(authentication.getType()) && isInternalPlatformToken(authentication))))
                .defaultIfEmpty(false);
    }

    @Override
    public Mono<CallerIdentity> callerIdentity() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .map(InternalAuthentication.class::cast)
                .map(authentication -> {
                    boolean administrator = isHumanPlatformAdministrator(authentication);
                    boolean platform = !administrator && (authentication.isAdmin()
                            || (AuthenticationType.CLIENT.equals(authentication.getType()) && isInternalPlatformToken(authentication)));
                    return new CallerIdentity(principalType(authentication), principalId(authentication), administrator, platform);
                });
    }

    @Override
    public Mono<Boolean> isHumanPlatformAdministrator() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .map(a -> a instanceof InternalAuthentication authentication && isHumanPlatformAdministrator(authentication))
                .defaultIfEmpty(false);
    }

    /** The token built by {@code InternalCall} (in-memory bridges): never a human. */
    static final String INTERNAL_CALL_TOKEN = "graal-internal-call";

    /**
     * A USER of the platform tenant ({@code isAdmin}, type {@code USER}, resolved user), never a machine
     * token: the watcher's system identity carries {@code isAdmin} but is a {@code CLIENT}, the bridges'
     * internal call and {@code graal-seed} are {@code CLIENT}s; the {@code graal-internal-call} token is excluded in
     * addition, whatever its type.
     */
    static boolean isHumanPlatformAdministrator(InternalAuthentication authentication) {
        if (!authentication.isAdmin() || !AuthenticationType.USER.equals(authentication.getType()) || authentication.getUser() == null) {
            return false;
        }
        return !(authentication.getPrincipal() instanceof Jwt jwt && INTERNAL_CALL_TOKEN.equals(jwt.getTokenValue()));
    }

    /**
     * Principal type as stored in {@code s_iam.role_assignment.principal_type}:
     * {@code user}, {@code client} or {@code device}, lowercase.
     */
    protected static String principalType(InternalAuthentication authentication) {
        return authentication.getType().toString().toLowerCase(Locale.ROOT);
    }

    /**
     * Identifier of the principal as stored in
     * {@code s_iam.role_assignment.principal_id}:
     * <ul>
     *   <li>a user (including an Application that carries the {@code user} claim):
     *       the <strong>internal</strong> identifier of the user — the one returned by
     *       {@code GET /me};</li>
     *   <li>a machine token without a user: the token's {@code azp}, failing that its {@code sub}.
     *       For a graal Application, {@code azp} <em>is</em> its identifier.</li>
     * </ul>
     * {@code null} if nothing is identifiable: the caller must then refuse.
     */
    /** {@link #principalId}, for the domains: the identity under which RBAC checks the caller. */
    public static String principalIdOf(InternalAuthentication authentication) {
        return principalId(authentication);
    }

    protected static String principalId(InternalAuthentication authentication) {
        if (authentication.getUser() != null && isNotBlank(authentication.getUser().getId())) {
            return authentication.getUser().getId();
        }
        if (authentication.getPrincipal() instanceof Jwt jwt) {
            String azp = jwt.getClaimAsString("azp");
            return isNotBlank(azp) ? azp.trim() : (isNotBlank(jwt.getSubject()) ? jwt.getSubject().trim() : null);
        }
        return null;
    }

    /**
     * True if the token is a machine token issued by the <strong>platform</strong> realm and
     * carrying the required realm role. It is the only case where a client token keeps a blank check:
     * the internal calls from {@code graal-api} to itself.
     */
    private boolean isInternalPlatformToken(InternalAuthentication authentication) {
        if (!(authentication.getPrincipal() instanceof Jwt jwt)) {
            return false;
        }
        String issuer = jwt.getClaimAsString(JwtClaimNames.ISS);
        if (issuer == null || !issuer.endsWith("/realms/" + SharedConstants.ADMIN_REALM)) {
            return false;
        }
        if (!isNotBlank(this.adminRealmRole)) {
            return true;
        }
        if (hasRealmRole(jwt, this.adminRealmRole)) {
            return true;
        }
        log.warn("Machine token {} from the platform realm does not carry the realm role '{}': treated as a regular principal",
                jwt.getClaimAsString("azp"), this.adminRealmRole);
        return false;
    }

    private static boolean isNotBlank(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private static boolean hasRealmRole(Jwt jwt, String role) {
        Object realmAccess = jwt.getClaim("realm_access");
        if (realmAccess instanceof java.util.Map<?, ?> map) {
            Object roles = map.get("roles");
            if (roles instanceof Iterable<?> iterable) {
                for (Object r : iterable) {
                    if (role.equals(String.valueOf(r))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private Tuple2<String, String> extractTypeAndId(Object target) {
        Class<?> typeClass = ClassUtils.getUserClass(target.getClass());
        String resourceType = typeClass.getSimpleName().toLowerCase(Locale.ROOT);
        String resourceId = invokeGetIdMethod(target, typeClass);

        Assert.notNull(resourceId, "getId() is required to return a non-null value");
        Assert.isInstanceOf(String.class, resourceId, "Getter must provide a return value of type String");
        return Tuples.of(resourceType, resourceId);
    }

    private String invokeGetIdMethod(Object object, Class<?> typeClass) {
        try {
            Method method = typeClass.getMethod("getId");
            return (String) method.invoke(object);
        } catch (Exception ex) {
            throw new RuntimeException("Could not extract identity from object " + object, ex);
        }
    }

    /**
     * A pattern is either the permission itself or {@code <prefix>/*}. The slash stays in the prefix: without it
     * {@code /identity/*} also opened {@code /identity-provider/…}.
     */
    protected static boolean checkPermissions(String permission, List<String> permissions) {
        return Objects.requireNonNull(permissions)
                .stream()
                .map(p -> {
                    if (p.endsWith("/*")) {
                        return permission.startsWith(p.substring(0, p.length() - 1));
                    }
                    return permission.equals(p);
                })
                .anyMatch(b -> b);
    }
}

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

import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

public interface RbacService {

    Mono<Boolean> hasPermission(Tenant tenant, Scope scope);

    Mono<Boolean> hasAnyPermissions(Tenant tenant, List<Scope> scopes);

    Mono<Boolean> hasPermission(Tenant tenant, Object target, String permission);

    Mono<Boolean> hasPermission(Tenant tenant, String type, String id, String permission);

    /**
     * What the caller holds for {@code permission} on the resources of one type, in one query per principal (the
     * user and each of their groups, or the machine client): the question of a LIST, which {@link #hasPermission}
     * would ask once per row. Same principals and same wildcard rule as {@link #hasPermission(Tenant, Scope)}.
     * Nothing by default.
     */
    default Mono<GrantedResources> grantedResources(Tenant tenant, String resourceType, String permission) {
        return Mono.just(GrantedResources.NONE);
    }

    /**
     * The same for a named principal, groups included for a user: for a component that acts on behalf of
     * someone else than the caller. A platform administrator is not recognized here (no token to read).
     */
    default Mono<GrantedResources> grantedResources(Tenant tenant, String resourceType, String permission,
                                                    String principalType, String principalId) {
        return Mono.just(GrantedResources.NONE);
    }

    Mono<Void> assign(Tenant tenant, String roleId, String principalType, String principalId, String resourceType, String resourceId);

    Mono<Void> assignForCurrentUser(Tenant tenant, String roleId, String resourceType, String resourceId);

    /**
     * Removes ALL the assignments carried by a deleted resource (debt 17, 2026-10-03):
     * without this, {@code s_iam.role_assignment} kept rows pointing to a vanished resource — and a
     * ghost permission the day an identifier was reused. Returns the number of rows removed.
     * Nothing by default ({@code LocalRbacServiceImpl} implements it): it is a cleanup, never a check.
     */
    default Mono<Long> forgetResource(Tenant tenant, String resourceType, String resourceId) {
        return Mono.just(0L);
    }

    /** The counterpart for a deleted PRINCIPAL (user, identity, application): its assignments go. */
    default Mono<Long> forgetPrincipal(Tenant tenant, String principalType, String principalId) {
        return Mono.just(0L);
    }

    <T> Mono<T> doIfAnyPermissions(Tenant tenant, List<Scope> scopes, Mono<T> mono);

    <T> Mono<T> doIfAllPermissions(Tenant tenant, List<Scope> scopes, Mono<T> mono);

    <T> Mono<T> doIfPermission(Tenant tenant, Scope scope, Mono<T> mono);

    <T> Mono<T> doIfPermission(Tenant tenant, String type, String id, String permission, Mono<T> mono);

    <T> Flux<T> doIfPermission(Tenant tenant, Scope scope, Flux<T> flux);

    <T> Mono<T> doIfPermission(Tenant tenant, Object target, String permission, Mono<T> mono);

    Mono<Boolean> hasPermission(Tenant tenant, Scope scope, String principalType, String principalId);

    /**
     * The permission patterns a principal holds on a resource: its own assignments and, for a user, those of the
     * groups it is a member of. The same union that {@link #hasPermission(Tenant, Scope)} decides on.
     */
    Flux<String> effectivePermissions(Tenant tenant, String principalType, String principalId, String resourceType, String resourceId);

    <T> Mono<T> doIfPermission(Tenant tenant, Scope scope, String principalType, String principalId, Mono<T> mono);

    <T> Flux<T> doIfPermission(Tenant tenant, String type, String id, String permission, Flux<T> flux);

    <T> Flux<T> doIfAnyPermissions(Tenant tenant, List<Scope> scopes, Flux<T> flux);

    /**
     * True if the caller is the PLATFORM administrator — a user resolved in the
     * {@code graal-admin} tenant ({@code isAdmin}) or a machine token of the platform realm
     * carrying the required role — and not a mere tenant administrator. By default: false.
     */
    default Mono<Boolean> isPlatformAdministrator() {
        return Mono.just(false);
    }

    /**
     * True if the caller is a HUMAN platform administrator: a USER resolved in the {@code graal-admin}
     * tenant ({@code isAdmin}). Never a machine token — neither the bridges' internal call
     * ({@code InternalCall}, {@code graal-internal-call} token), nor the watcher's system identity, nor
     * {@code graal-seed} —, which {@link #isPlatformAdministrator()} recognizes. For actions that no automaton must
     * perform in place of a human (trial with no end or cap, review of 2026-11-07). By default: false.
     */
    default Mono<Boolean> isHumanPlatformAdministrator() {
        return Mono.just(false);
    }

    /** The groups a user is a member of, for those who must tell a module who reads. */
    default reactor.core.publisher.Flux<String> groupsOfUser(Tenant tenant, String userId) {
        return reactor.core.publisher.Flux.empty();
    }

    /** Who the current request acts as; empty without a request. Nobody by default. */
    default Mono<CallerIdentity> callerIdentity() {
        return Mono.empty();
    }
}

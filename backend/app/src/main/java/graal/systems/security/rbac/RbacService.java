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

    Mono<Void> assign(Tenant tenant, String roleId, String principalType, String principalId, String resourceType, String resourceId);

    Mono<Void> assignForCurrentUser(Tenant tenant, String roleId, String resourceType, String resourceId);

    /**
     * Retire TOUTES les affectations portées par une ressource supprimée (dette 17, 2026-10-03) :
     * sans cela, {@code s_iam.role_assignment} gardait des lignes vers une ressource disparue — et un
     * droit fantôme le jour où un identifiant serait réutilisé. Rend le nombre de lignes retirées.
     * Par défaut rien ({@code LocalRbacServiceImpl} l'implémente) : c'est un ménage, jamais un contrôle.
     */
    default Mono<Long> forgetResource(Tenant tenant, String resourceType, String resourceId) {
        return Mono.just(0L);
    }

    /** Le pendant pour un PRINCIPAL supprimé (utilisateur, identité, application) : ses affectations partent. */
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

    <T> Mono<T> doIfPermission(Tenant tenant, Scope scope, String principalType, String principalId, Mono<T> mono);

    <T> Flux<T> doIfPermission(Tenant tenant, String type, String id, String permission, Flux<T> flux);

    <T> Flux<T> doIfAnyPermissions(Tenant tenant, List<Scope> scopes, Flux<T> flux);

    /**
     * Vrai si l'appelant est l'administrateur de la PLATEFORME — un utilisateur resolu dans le
     * locataire {@code graal-admin} ({@code isAdmin}) ou un jeton machine du realm plateforme
     * portant le role exige — et non un simple administrateur de locataire. Par defaut : faux.
     */
    default Mono<Boolean> isPlatformAdministrator() {
        return Mono.just(false);
    }

    /**
     * Vrai si l'appelant est un administrateur de la plateforme HUMAIN : un UTILISATEUR résolu dans le locataire
     * {@code graal-admin} ({@code isAdmin}). Jamais un jeton machine — ni l'appel interne des ponts
     * ({@code InternalCall}, jeton {@code graal-internal-call}), ni l'identité système du watcher, ni
     * {@code graal-seed} —, que {@link #isPlatformAdministrator()} reconnaît. Pour les gestes qu'aucun automate ne
     * doit faire à la place d'un humain (essai sans fin ni plafond, revue du 2026-11-07). Par défaut : faux.
     */
    default Mono<Boolean> isHumanPlatformAdministrator() {
        return Mono.just(false);
    }
}

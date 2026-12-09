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
import graal.systems.core.date.InstantFactory;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.security.rbac.AbstractRbacService;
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
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class RoleManager implements RoleManagerInputPort {

    /**
     * Les clients PUBLICS d'un realm de locataire (console, CLI du lot KG2b) : leur {@code azp} est celui de tous les
     * utilisateurs du realm, une affectation {@code client/<id>} vaudrait pour chacun (revue sécurité du 2026-11-09).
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
     * F8.8 (2026-10-11) : une affectation ou un retrait du role Tenant Administrator resynchronise les
     * comptes soumis au double facteur ({@code ADMINS}), sans etre attendu ni faire echouer l'ecriture.
     */
    @lombok.Setter(onMethod_ = @Autowired(required = false))
    private graal.systems.iam.port.MfaPolicyManagerInputPort mfaPolicyManager;

    static final String TENANT_ADMINISTRATOR = "0000-0000-0000-0001";

    private void resyncMfaIfAdministrator(Tenant tenant, RoleAssignment assignment) {
        if (this.mfaPolicyManager != null && assignment != null && TENANT_ADMINISTRATOR.equals(assignment.getRoleId())) {
            this.mfaPolicyManager.resyncAdministrators(tenant).subscribe();
        }
    }

    /**
     * Le principal d'une affectation, pour les listes. Chantier 11 (2026-09-25) : une affectation
     * {@code principal_type = 'client'} — celle qu'un agent MCP recoit depuis le correctif RBAC du
     * S3 — faisait tomber TOUTE la liste en {@code 400 UNKNOWN} (« Unknown principal type client »).
     * Un jeton machine est une Identity ({@code POST /identities}, son id est le {@code clientId}),
     * une Application ({@code POST /applications}), ou un client pose a la main dans Keycloak :
     * dans ce dernier cas on rend l'identifiant tel quel plutot que de casser la liste.
     * Le secret d'une Identity n'est jamais rendu ici.
     */
    private Mono<?> principalOf(Tenant tenant, RoleAssignment assignment) {
        String type = assignment.getPrincipalType();
        String id = assignment.getPrincipalId();
        if ("identity".equalsIgnoreCase(type)) {
            return this.localIdentityRepositoryAdapter.findIdentityById(tenant, id).map(RoleManager::withoutSecret);
        } else if ("user".equalsIgnoreCase(type)) {
            return this.localUserRepositoryAdapter.findUserById(tenant, id);
        } else if ("group".equalsIgnoreCase(type)) {
            return this.localGroupRepositoryAdapter.findGroupById(tenant, id);
        } else if (AbstractRbacService.PRINCIPAL_TYPE_CLIENT.equalsIgnoreCase(type)) {
            return this.localIdentityRepositoryAdapter.findIdentityById(tenant, id).map(RoleManager::withoutSecret)
                    .cast(Object.class)
                    .switchIfEmpty(Mono.defer(() -> this.localApplicationRepositoryAdapter.findApplicationById(tenant, id).cast(Object.class)))
                    .switchIfEmpty(Mono.fromSupplier(() -> Map.of("id", id, "type", AbstractRbacService.PRINCIPAL_TYPE_CLIENT)));
        }
        // Un type de principal inconnu (`device`, ou une valeur posee a la main en base) ne doit pas
        // faire tomber la COLLECTION : la console affiche un ecran d'affectations, et une ligne
        // qu'on ne sait pas decrire vaut mieux qu'un 400 sur tout l'ecran. Mesure du chantier 13
        // (docs/handoff/J3-13.md §2) : `GET /assignments` rendait 400 UNKNOWN des qu'un principal
        // `client` etait present — c'est-a-dire des qu'un agent MCP avait des droits, donc dans le
        // decor meme de l'acte 7b. On journalise et on rend l'identifiant nu.
        log.warn("Unknown principal type {} on assignment {} ({}/{}): rendered as a bare identifier",
                type, assignment.getId(), assignment.getResourceType(), assignment.getResourceId());
        return Mono.fromSupplier(() -> Map.of("id", String.valueOf(id), "type", String.valueOf(type)));
    }

    private static Identity withoutSecret(Identity identity) {
        identity.setSecret(null);
        return identity;
    }

    @Override
    public Mono<Boolean> hasPermission(Tenant tenant, String permission, String resourceType, String resourceId) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .flatMap(a -> {
                    InternalAuthentication authentication = (InternalAuthentication) a;

                    // Grant if from another API (internal client)
                    if (AuthenticationType.CLIENT.equals(authentication.getType())) {
                        // Un jeton machine n'accorde que s'il est celui de la PLATEFORME (rôle platform-admin) : avant, tout
                        // jeton du realm admin, et `return null` (donc un 500) pour un client d'un autre realm (2026-10-03).
                        return this.rbacService.isPlatformAdministrator();
                        // If authentication from user, grant if user has action /<<resource type>>/grant
                    } else if (AuthenticationType.USER.equals(authentication.getType())) {
                        return this.rbacService.hasPermission(tenant, Scope.of(resourceType, resourceId, permission), "user", authentication.getUser().getId());
                    }
                    return Mono.error(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException());
                });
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
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.ROLE_CREATE,
                internalCreateRole(tenant, role));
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
                                            // Le rôle d'abord : s'il n'est pas du locataire, rien d'autre n'est touché.
                                            this.roleRepositoryAdapter.deleteRole(tenant, role)
                                                    .then(this.roleRepositoryAdapter.deleteRoleAssignmentByRole(tenant, role))
                                                    .then(this.roleRepositoryAdapter.deletePermissionByRole(tenant, role))
                                                    .thenReturn(role)
                                    );
                        }
                );
    }

    /**
     * La ressource affectée existe dans le locataire (2026-10-06, l'ancien {@code TODO check resource existence}
     * de {@code RoleAssignmentHandler}). Avant, un Tenant Administrator — ou le jeton de la plateforme —
     * posait une affectation sur un identifiant quelconque : une ligne morte, ou un droit posé à l'avance
     * sur une ressource à venir. 400 {@code RESOURCE_NOT_FOUND}, comme {@code ROLE_NOT_FOUND} : c'est le
     * CORPS qui désigne un objet absent, pas l'URL. Vérifié APRÈS le droit de partager : un appelant sans
     * {@code /<type>/grant} n'apprend rien de l'existence (RightBeforeValidationTest).
     */
    private Mono<Boolean> existingResource(Tenant tenant, RoleAssignment assignment) {
        return this.resourceRegistryAdapter.exists(tenant, assignment.getResourceType(), assignment.getResourceId())
                .filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.RESOURCE_NOT_FOUND.wrapAsException(
                        assignment.getResourceType(), assignment.getResourceId())));
    }

    /** Les champs sans lesquels une affectation ne désigne rien : 400 MISSING_PARAMETER qui les nomme. */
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

    /** Le rôle existe et est visible, la ressource existe : alors seulement l'écriture. */
    private Mono<RoleAssignment> checkedCreation(Tenant tenant, RoleAssignment assignment) {
        if ("client".equalsIgnoreCase(assignment.getPrincipalType()) && assignment.getPrincipalId() != null
                && (assignment.getPrincipalId().equals(this.cliClientId) || assignment.getPrincipalId().equals(this.uiClientId))) {
            return Mono.error(StandardErrorCodes.ASSIGNMENT_PRINCIPAL_RESERVED.wrapAsException(assignment.getPrincipalId()));
        }
        return visibleRole(tenant, assignment)
                .then(existingResource(tenant, assignment))
                .then(Mono.defer(() -> this.roleRepositoryAdapter.createRoleAssignment(tenant, assignment)));
    }

    /** Le rôle affecté existe ET est visible du locataire (de la plateforme, ou le sien) : jamais celui d'un autre. */
    private Mono<Role> visibleRole(Tenant tenant, RoleAssignment assignment) {
        return this.roleRepositoryAdapter.findRoleById(tenant, assignment.getRoleId())
                .switchIfEmpty(Mono.error(StandardErrorCodes.ROLE_NOT_FOUND.wrapAsException(assignment.getRoleId())));
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<RoleAssignment> createRoleAssignment(Tenant tenant, RoleAssignment assignment) {
        assignment.setCreated(this.instantFactory.now());
        assignment.setUpdated(this.instantFactory.now());
        return complete(assignment).then(ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .flatMap(a -> {
                    InternalAuthentication authentication = (InternalAuthentication) a;

                    // Grant if from another API (internal client)
                    if (AuthenticationType.CLIENT.equals(authentication.getType())) {
                        // Le jeton machine de la PLATEFORME seul (rôle platform-admin, 2026-10-03). Avant, TOUT
                        // jeton client du realm admin — une Application ou une identité de job du locataire
                        // graal-admin — affectait n'importe quel rôle sur n'importe quelle ressource.
                        return this.rbacService.isPlatformAdministrator().flatMap(platform -> platform
                                ? checkedCreation(tenant, assignment)
                                : Mono.<RoleAssignment>error(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException()));
                        // If authentication from user, grant if user has action /<<resource type>>/grant
                    } else if (AuthenticationType.USER.equals(authentication.getType())) {
                        return this.rbacService.doIfPermission(tenant, assignment.getResourceType(), assignment.getResourceId(), CommonActions.S + assignment.getResourceType() + CommonActions.S + CommonActions.GRANT,
                                Mono.defer(() -> checkedCreation(tenant, assignment))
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
                        // Même règle que la création : le jeton machine de la PLATEFORME seul (2026-10-03).
                        return this.rbacService.isPlatformAdministrator().flatMap(platform -> platform
                                ? this.roleRepositoryAdapter.deleteRoleAssignment(tenant, assignment)
                                : Mono.<Void>error(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException()));
                        // If authentication from user:
                        // - can not change inherited roles // TODO
                        // - change grant if user has action /<<resource type>>/grant
                    } else if (AuthenticationType.USER.equals(authentication.getType())) {
                        return this.rbacService.doIfPermission(tenant, assignment.getResourceType(), assignment.getResourceId(), CommonActions.S + assignment.getResourceType() + CommonActions.S + CommonActions.GRANT,
                                this.roleRepositoryAdapter.deleteRoleAssignment(tenant, assignment)
                        );
                    }
                    return Mono.error(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException());
                }).then()
                .doOnSuccess(done -> resyncMfaIfAdministrator(tenant, assignment));
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<String> findPermissionsForPrincipalAndResource(Tenant tenant, String principalType, String principalId, String resourceType, String resourceId) {
        return this.roleRepositoryAdapter.findPermissionsForPrincipalAndResource(tenant, principalType, principalId, resourceType, resourceId);
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<RoleAndAssignment> findRolesAssignedForUser(Tenant tenant, User user) {
        return this.roleRepositoryAdapter.findRolesAssignedForUser(tenant, user);
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<RoleAndAssignment> findRolesAssignedForIdentity(Tenant tenant, Identity identity) {
        return this.roleRepositoryAdapter.findRolesAssignedForIdentity(tenant, identity);
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<RoleAndAssignment> findRolesAssignedForGroup(Tenant tenant, Group group) {
        return this.roleRepositoryAdapter.findRolesAssignedForGroup(tenant, group);
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<RoleAndPrincipalAndAssignment> findRolesAssignedForResource(Tenant tenant, String type, String id) {
        // Une transaction = UNE connexion R2DBC. Deux pièges, mesurés le 2026-10-01/02 sur
        // GET /assignments : (1) un flatMap sans borne y empilait une requête par affectation et
        // débordait sa file (« request queue limit is exceeded », 500) ; (2) un concatMap direct
        // INTERBLOQUAIT : le curseur des affectations reste ouvert sur la connexion pendant que la
        // lecture du principal l'attend (requête suspendue, jamais journalisée). D'où : lire toutes
        // les affectations d'abord (le curseur se ferme), puis les principaux un à un.
        // La carte des droits d'une ressource (2026-10-05, ReadsRequireAPermissionTest) : tout membre la lisait.
        // Désormais qui peut la PARTAGER (/<type>/grant, la règle de createRoleAssignment) ou /tenant/admin la voit
        // entière ; un autre n'y voit que SES affectations.
        return canGrant(tenant, type, id).flatMapMany(all -> this.roleRepositoryAdapter.findRolesAssignedForResource(tenant, type, id)
                .collectList()
                .flatMapIterable(list -> list)
                .filterWhen(r -> all ? Mono.just(true) : isMine(r.getAssignment()))
                .concatMap(r -> principalOf(tenant, r.getAssignment())
                        .map(p -> new RoleAndPrincipalAndAssignment(r.getRole(), r.getAssignment(), p))));
    }

    /** /tenant/admin, ou le droit de partager la ressource ({@code /<type>/grant} sur elle). */
    private Mono<Boolean> canGrant(Tenant tenant, String type, String id) {
        return this.rbacService.hasAnyPermissions(tenant, List.of(
                Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN),
                Scope.of(type, id, CommonActions.S + type + CommonActions.S + CommonActions.GRANT)));
    }

    /** L'affectation porte-t-elle sur l'appelant lui-même (utilisateur) ? */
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
        // Une transaction = UNE connexion R2DBC. Deux pièges, mesurés le 2026-10-01/02 sur
        // GET /assignments : (1) un flatMap sans borne y empilait une requête par affectation et
        // débordait sa file (« request queue limit is exceeded », 500) ; (2) un concatMap direct
        // INTERBLOQUAIT : le curseur des affectations reste ouvert sur la connexion pendant que la
        // lecture du principal l'attend (requête suspendue, jamais journalisée). D'où : lire toutes
        // les affectations d'abord (le curseur se ferme), puis les principaux un à un.
        // TOUTES les affectations du locataire — qui a quel rôle sur quoi — se lisaient par tout membre (2026-10-05).
        // /tenant/admin seul ; un autre reçoit 403, et la console se replie sur les affectations des ressources
        // qu'il peut voir (listAssignments) ; les siennes restent lisibles par /me/roles.
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN,
                Flux.defer(() -> this.roleRepositoryAdapter.findRolesAssignment(tenant)
                        .collectList()
                        .flatMapIterable(list -> list)
                        .concatMap(r -> principalOf(tenant, r.getAssignment())
                                .map(p -> new RoleAndPrincipalAndAssignment(r.getRole(), r.getAssignment(), p)))));
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<RoleAssignment> findRoleAssignmentById(Tenant tenant, String assignmentId) {
        // La sienne, ou celle d'une ressource qu'on peut partager (ou /tenant/admin) ; sinon introuvable (anti-oracle).
        return this.roleRepositoryAdapter.findRoleAssignmentById(tenant, assignmentId)
                .filterWhen(a -> isMine(a).flatMap(mine -> mine ? Mono.just(true) : canGrant(tenant, a.getResourceType(), a.getResourceId())));
    }
}

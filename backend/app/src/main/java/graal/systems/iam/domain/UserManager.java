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

    @Override
    public Flux<AuditLog> getAuditLogs(Tenant tenant, User user) {
        // Les connexions d'un utilisateur (IP comprises) : lui-même, ou qui lit l'audit du locataire (2026-10-05 ;
        // avant, quiconque lisait l'annuaire lisait les connexions de tous).
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .map(a -> a instanceof InternalAuthentication internal && internal.getUser() != null
                        && user.getId() != null && user.getId().equals(internal.getUser().getId()))
                .defaultIfEmpty(false)
                .flatMapMany(self -> self ? this.remoteUserRegistryAdapter.getAuditLogs(tenant, user)
                        : this.rbacService.doIfAnyPermissions(tenant, auditReaders(tenant), this.remoteUserRegistryAdapter.getAuditLogs(tenant, user)));
    }

    /** Lire l'audit du locataire : /tenant/admin ou /audit/read, comme le journal des actions (AuditActionManager). */
    private static List<Scope> auditReaders(Tenant tenant) {
        return List.of(Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN),
                Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.AUDIT_READ));
    }

    @Override
    public Flux<AuditLog> getAuditLogs(Tenant tenant) {
        // Les connexions de TOUS les utilisateurs du locataire, IP et fiches comprises, ne vérifiaient AUCUN droit
        // (2026-10-05) : tout membre les lisait. /tenant/admin ou /audit/read.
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
     * L'annuaire du locataire, sous {@code /user/read} sur lui (2026-10-03) : Tenant Member, Tenant
     * Privileged et Tenant Administrator le portent au catalogue. Avant, TOUT jeton du locataire le
     * lisait — un utilisateur sans aucune affectation, et l'identité d'un job, donc le code qu'un run
     * exécute (noms, courriels, liens Keycloak). Les ponts appellent sous {@code InternalCall}.
     */
    @Override
    public Flux<User> findUsers(Tenant tenant) {
        // ADR 0121 §5 : aussi pour qui détient /project/grant sur au moins un projet du locataire (le lead d'un
        // projet choisit à qui donner un rôle sans recevoir Tenant Member).
        return this.directoryReaders.doIfDirectoryReader(tenant,
                        List.of(Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.USER_READ)),
                        this.localUserRepositoryAdapter.findUsers(tenant).map(anon()).collectList())
                .flatMapMany(Flux::fromIterable);
    }

    /** Une fiche : la sienne toujours, celle d'un autre sous {@code /user/read} sur le locataire. */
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
     * Ce qu'un utilisateur change de LUI-MÊME sans droit (liste BLANCHE, revue sécurité du 2026-12-06) : son nom
     * affiché et sa description — ce que la console édite d'une fiche. Le courriel n'y est pas : il part vers
     * Keycloak sans vérification et désigne le compte qu'un annuaire SCIM ADOPTE ({@code ScimManager#designates}),
     * comme le nom de connexion.
     */
    static final Set<String> SELF_EDITABLE = Set.of("firstname", "lastname", "description");

    /**
     * Tous les autres champs de la fiche (nom JSON), comparés avant/après le patch. {@code password} n'y est pas :
     * en écriture seule, il est absent du document patché, refusé par le handler (USER_PASSWORD_NOT_PATCHABLE) et
     * jamais écrit par {@code updateUser}. Un champ ajouté à {@link User} doit être rangé ici ou dans
     * {@link #SELF_EDITABLE} ({@code SelfEditableUserFieldsTest}).
     */
    static final Map<String, Function<User, Object>> NOT_SELF_EDITABLE;

    static {
        Map<String, Function<User, Object>> fields = new LinkedHashMap<>();
        fields.put("id", User::getId);
        fields.put("origin", User::getOrigin);
        fields.put("username", User::getUsername);
        fields.put("remote_user_id", User::getRemoteUserId);
        fields.put("email", User::getEmail);
        fields.put("created", User::getCreated);
        fields.put("updated", User::getUpdated);
        fields.put("metadata", User::getMetadata);
        fields.put("locked", User::isLocked);
        NOT_SELF_EDITABLE = Collections.unmodifiableMap(fields);
    }

    /** Les champs hors de la liste blanche que le patch change (vide : le patch reste dans le profil). */
    static List<String> notSelfEditableChanges(User before, User after) {
        return NOT_SELF_EDITABLE.entrySet().stream()
                .filter(e -> !Objects.equals(e.getValue().apply(before), e.getValue().apply(after)))
                .map(Map.Entry::getKey)
                .toList();
    }

    /** Longueur des colonnes {@code s_iam.user.firstname/lastname} (VARCHAR(255)) et de Keycloak (validateur {@code length}). */
    static final int NAME_MAX_LENGTH = 255;

    /**
     * Prénom et nom CHANGÉS par le patch, validés AVANT toute écriture (revue sécurité de #1035, 2026-12-06) : plus de
     * 255 caractères, la base refusait (500) ou Keycloak refusait APRÈS la base — fiche locale et compte divergents ;
     * un caractère de contrôle (saut de ligne…) passait dans les courriels, les cartes de webhook et les journaux.
     * Seuls les champs changés sont jugés : une fiche ancienne non conforme reste éditable pour le reste.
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
     * Sa propre fiche, dans la liste blanche : Keycloak D'ABORD (un refus du serveur d'identité ne laisse rien
     * d'écrit en base), puis un UPDATE CIBLÉ des seuls champs du profil
     * ({@link LocalUserRepositoryAdapter#updateProfile}). Réécrire toute la ligne, lue au début de la requête,
     * effaçait un verrouillage posé entre-temps par un administrateur (revue sécurité de #1035).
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
                            // Revue sécurité du 2026-12-06 : cette branche écrivait TOUT le patch sans droit — une
                            // utilisatrice verrouillée se déverrouillait (`replace /locked false`), changeait son nom de
                            // connexion, son courriel (clés de l'adoption SCIM), son origine, ses marques SCIM. Soi-même :
                            // la liste BLANCHE seule ; tout autre champ changé exige /user/edit, sinon 403 nommé, avant
                            // toute écriture (ni base, ni Keycloak).
                            List<String> outside = notSelfEditableChanges(oldUser, newUser);
                            if (outside.isEmpty()) {
                                return writeOwnProfile(tenant, newUser);
                            }
                            return this.rbacService.hasPermission(tenant, CommonActions.USER, oldUser.getId(), CommonActions.USER_EDIT)
                                    .flatMap(allowed -> allowed ? write
                                            : Mono.error(new ForbiddenException(StandardErrorCodes.USER_FIELD_NOT_SELF_EDITABLE.getError(String.join(", ", outside)))));
                        } else {
                            return this.rbacService.doIfPermission(tenant, CommonActions.USER, oldUser.getId(), CommonActions.USER_EDIT,
                                    Mono.defer(() -> invalidProfile(oldUser, newUser)
                                            .<Mono<User>>map(error -> Mono.error(new InternalException(error)))
                                            .orElseGet(() -> this.localUserRepositoryAdapter.updateUser(tenant, newUser)
                                            .flatMap(user -> {
                                                if (user.getRemoteUserId() != null && !user.getRemoteUserId().isEmpty()) {
                                                    return this.remoteUserRegistryAdapter.updateUser(tenant, user);
                                                } else {
                                                    return Mono.just(user);
                                                }
                                            })))
                            );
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
        log.info("Create user {}/{} for tenant {}/{}", user.getUsername(), user.getEmail(), tenant.getName(), tenant.getId());
        Instant now = this.instantFactory.now();
        user.setUpdated(now);
        user.setCreated(now);
        user.setId(UUID.randomUUID().toString());
        // TODO Transaction

        // Audit du 2026-10-03 : aucun droit n'était vérifié. /user/create sur le locataire.
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.USER_CREATE,
                Mono.defer(() -> this.remoteUserRegistryAdapter.createUser(tenant, user)
                .onErrorStop()
                // Mono.defer : l'adaptateur R2DBC peut lever AVANT de rendre son Mono (`bind(nom, null)` sur une
                // colonne NOT NULL, `firstname` omis, facultatif au contrat). Sans lui, l'erreur sortait du
                // flatMap sans passer par la compensation : utilisateur Keycloak orphelin (mesuré le 2026-10-29).
                .flatMap(remoteUser -> Mono.defer(() -> this.localUserRepositoryAdapter.createUser(tenant, remoteUser))
                        // Meme defaut que TenantManager (J2 §4bis n°5) : `onErrorContinue` appelait
                        // deleteUser sans souscrire le Mono, donc l'utilisateur Keycloak restait
                        // orphelin quand la ligne en base echouait. On souscrit, ET on repropage.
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
        // Audit du 2026-10-03 : AUCUN droit n'était vérifié — tout utilisateur du locataire supprimait
        // n'importe quel compte, Keycloak compris. /user/delete sur l'utilisateur ; le Tenant
        // Administrator (/*) et le Tenant Privileged (/user/*) le portent au catalogue.
        return this.localUserRepositoryAdapter.findUserById(tenant, id)
                .flatMap(user -> this.rbacService.doIfPermission(tenant, CommonActions.USER, user.getId(), CommonActions.USER_DELETE,
                        Mono.defer(() -> {
                            log.info("Delete user {}/{} for tenant {}/{}", user.getUsername(), user.getId(), tenant.getName(), tenant.getId());
                            if (user.isLocked()) {
                                return Mono.error(StandardErrorCodes.USER_LOCKED.wrapAsException(id));
                            }
                            return this.remoteUserRegistryAdapter.deleteUser(tenant, user)
                                    .then(this.localUserRepositoryAdapter.deleteUserById(tenant, id))
                                    // Dette 17 : ses affectations, APRÈS la suppression.
                                    .then(Mono.defer(() -> this.rbacService.forgetPrincipal(tenant, "user", user.getId())))
                                    .thenReturn(user);
                        })))
                .map(anon());
    }
}

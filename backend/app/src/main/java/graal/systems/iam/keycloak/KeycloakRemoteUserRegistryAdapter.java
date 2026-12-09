package graal.systems.iam.keycloak;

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

import com.google.common.collect.Lists;
import graal.systems.core.AuditLog;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.ConflictException;
import graal.systems.core.User;
import graal.systems.iam.FederatedIdentityLink;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.adapter.RemoteUserRegistryAdapter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.IOUtils;
import org.apache.commons.lang3.StringUtils;
import org.keycloak.admin.client.CreatedResponseUtil;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.UsersResource;
import org.keycloak.representations.idm.CredentialRepresentation;
import org.keycloak.representations.idm.EventRepresentation;
import org.keycloak.representations.idm.FederatedIdentityRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class KeycloakRemoteUserRegistryAdapter implements RemoteUserRegistryAdapter {

    public static final List<String> TYPES = Arrays.asList("LOGIN", "LOGIN_ERROR", "LOGOUT", "UPDATE_PASSWORD", "RESET_PASSWORD");
    private final Keycloak keycloakAdminClient;

    @Override
    public Flux<AuditLog> getAuditLogs(Tenant tenant, User user) {
        if (StringUtils.isEmpty(user.getRemoteUserId())) {
            return Flux.empty();
        }
        return Mono
                .fromCallable(() -> {
                    List<EventRepresentation> response = this.keycloakAdminClient.realms().realm(tenant.getRealm()).getEvents(TYPES, null, user.getRemoteUserId(), null, null, null, 0, 5000);
                    return response.stream().map(e -> {
                        AuditLog auditLog = new AuditLog();
                        auditLog.setIp(e.getIpAddress());
                        auditLog.setCreated(Instant.ofEpochMilli(e.getTime()));
                        auditLog.setType(e.getType().toLowerCase(Locale.ROOT));
                        return auditLog;
                    }).collect(Collectors.toList());
                })
                .flatMapMany(e -> Flux.fromIterable(e))
                .subscribeOn(Schedulers.boundedElastic())
                // un compte ou un realm que Keycloak ne connaît plus : pas de connexion à montrer, pas un 500
                .onErrorResume(KeycloakRemoteApplicationRegistryAdapter::isNotFound, e -> Flux.empty());
    }

    @Override
    public Flux<Tuple2<String, AuditLog>> getAuditLogs(Tenant tenant) {
        return Mono
                .fromCallable(() -> {
                    List<EventRepresentation> response = this.keycloakAdminClient.realms().realm(tenant.getRealm()).getEvents(TYPES, null, null, null, null, null, 0, 5000);
                    return response.stream()
                            .filter(e -> StringUtils.isNotBlank(e.getUserId()))
                            .map(e -> {
                                AuditLog auditLog = new AuditLog();
                                auditLog.setIp(e.getIpAddress());
                                auditLog.setCreated(Instant.ofEpochMilli(e.getTime()));
                                auditLog.setType(e.getType().toLowerCase(Locale.ROOT));
                                return Tuples.of(e.getUserId(), auditLog);
                            }).collect(Collectors.toList());
                })
                .flatMapMany(e -> Flux.fromIterable(e))
                .subscribeOn(Schedulers.boundedElastic())
                // un compte ou un realm que Keycloak ne connaît plus : pas de connexion à montrer, pas un 500
                .onErrorResume(KeycloakRemoteApplicationRegistryAdapter::isNotFound, e -> Flux.empty());
    }

    @Override
    public Mono<User> findUser(Tenant tenant, String remoteUserId) {
        return Mono
                .fromCallable(() -> {
                    UserRepresentation response;
                    try {
                        response = this.keycloakAdminClient.realms().realm(tenant.getRealm()).users().get(remoteUserId).toRepresentation();
                    } catch (Exception e) {
                        log.error("Can not find external user {} on {}/{}", remoteUserId, tenant.getName(), tenant.getId(), e);
                        throw StandardErrorCodes.EXTERNAL_USER_NOT_FOUND.wrapAsException(remoteUserId);
                    }
                    User user = new User();
                    user.setCreated(Instant.ofEpochMilli(response.getCreatedTimestamp()));
                    user.setUpdated(Instant.ofEpochMilli(response.getCreatedTimestamp()));
                    user.setUsername(response.getUsername());
                    user.setEmail(response.getEmail());
                    user.setFirstname(response.getFirstName());
                    user.setLastname(response.getLastName());
                    user.setRemoteUserId(response.getId());
                    user.setMetadata(new Metadata());
                    user.setOrigin("sso");
                    user.setPassword("unknown");
                    return user;
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<User> createUser(Tenant tenant, User user) {
        return Mono
                .fromCallable(() -> {
                    log.debug("Create user {} on {}/{},", user.getUsername(), tenant.getName(), tenant.getId());
                    try (Response response = this.keycloakAdminClient.realms().realm(tenant.getRealm()).users().create(withPassword(mapToUserRepresentation(tenant, user), user))) {
                        if (response.getStatus() != 201) {
                            log.error("Can not create user {} on {}/{}, got {} ({})", user.getUsername(), tenant.getName(), tenant.getId(), response.getStatusInfo().getReasonPhrase(), toString(response));
                            throw StandardErrorCodes.USER_CREATION_FAILED.wrapAsException(user.getUsername());
                        }
                        UserRepresentation userRepresentation = this.keycloakAdminClient.realms().realm(tenant.getRealm()).users().search(user.getUsername()).get(0);
                        user.setRemoteUserId(userRepresentation.getId());
                        return user;
                    }
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<Void> deleteUser(Tenant tenant, User user) {
        return Mono
                .fromCallable(() -> {
                    log.debug("Delete user {} on {}/{},", user.getUsername(), tenant.getName(), tenant.getId());
                    // A remote user id has been specified...
                    if (!StringUtils.isEmpty(user.getRemoteUserId())) {
                        try (Response response = this.keycloakAdminClient.realms().realm(tenant.getRealm()).users().delete(user.getRemoteUserId())) {
                            if (response.getStatus() == 404) {
                                // Déjà absent de Keycloak : l'objectif est atteint (2026-10-05, même règle que les
                                // applications). Avant, l'utilisateur ne se supprimait plus JAMAIS.
                                log.warn("Utilisateur {} absent de Keycloak ({}/{}) : déjà supprimé, la suppression continue",
                                        user.getUsername(), tenant.getName(), tenant.getId());
                                return true;
                            }
                            if (response.getStatus() != 204) {
                                log.error("Can not delete user {}/{} on {}/{}, got {} ({})", user.getUsername(), user.getRemoteUserId(), tenant.getName(), tenant.getId(), response.getStatusInfo().getReasonPhrase(), toString(response));
                                throw StandardErrorCodes.USER_DELETION_FAILED.wrapAsException(user.getUsername());
                            }
                        }
                    } else {
                        // no remote user id, try by username
                        List<UserRepresentation> users = this.keycloakAdminClient.realms().realm(tenant.getRealm()).users().search(user.getUsername());
                        users = users.stream().filter(u -> u.getUsername().equalsIgnoreCase(user.getUsername())).toList();
                        if (users != null && users.size() == 1) {
                            this.keycloakAdminClient.realms().realm(tenant.getRealm()).users().delete(users.get(0).getId());
                        } else if (users == null || users.size() == 0) {
                            log.warn("Utilisateur {}/{} absent de Keycloak ({}/{}) : déjà supprimé, la suppression continue",
                                    user.getId(), user.getUsername(), tenant.getName(), tenant.getId());
                        } else if (users != null && users.size() > 0) {
                            log.warn("Can not delete user {}/{} on {}/{}, multiple users found", user.getId(), user.getUsername(), tenant.getName(), tenant.getId());
                            throw StandardErrorCodes.USER_DELETION_FAILED.wrapAsException(user.getId());
                        }
                    }
                    return true;
                })
                .subscribeOn(Schedulers.boundedElastic())
                // Un 404 de l'administration Keycloak, nu ou enveloppé par resteasy : déjà absent, l'objectif est
                // atteint (2026-10-05, même règle que les applications) — sinon la ressource ne se supprime plus jamais.
                .onErrorResume(KeycloakRemoteApplicationRegistryAdapter::isNotFound, e -> {
                    log.warn("Utilisateur {} absent(e) de Keycloak ({}/{}) : déjà supprimé(e), la suppression continue",
                            user.getUsername(), tenant.getName(), tenant.getId());
                    return Mono.just(true);
                })
                .then();
    }

    @Override
    public Mono<User> updateUser(Tenant tenant, User user) {
        return Mono
                .fromCallable(() -> {
                    log.debug("Update user {} on {}/{},", user.getUsername(), tenant.getName(), tenant.getId());
                    UserRepresentation representation = mapToUserRepresentation(tenant, user);
                    // Une mise à jour du profil ne touche pas à l'état du compte (ADR 0121) : Keycloak ne change
                    // `enabled` que s'il est posé. Avant, chaque mise à jour RÉACTIVAIT le compte — une personne
                    // désactivée par l'annuaire (SCIM `active: false`) se serait reconnectée après une retouche de
                    // sa fiche dans graal.
                    representation.setEnabled(null);
                    this.keycloakAdminClient.realms()
                            .realm(tenant.getRealm())
                            .users()
                            .get(user.getRemoteUserId())
                            .update(representation);
                    return user;
                })
                .subscribeOn(Schedulers.boundedElastic())
                // Un compte que Keycloak ne connaît plus (supprimé à côté) : erreur nommée, pas un 500 anonyme
                // (2026-10-29, NoServerErrorOnWritesTest, dès que la ligne locale s'écrit sans prénom).
                .onErrorMap(KeycloakRemoteApplicationRegistryAdapter::isNotFound,
                        e -> StandardErrorCodes.EXTERNAL_USER_NOT_FOUND.wrapAsException(user.getRemoteUserId()));
    }

    @Override
    public Mono<User> updatePassword(final Tenant tenant, final User user) {
        return Mono
                .fromCallable(() -> {
                    this.keycloakAdminClient
                            .realms()
                            .realm(tenant.getRealm())
                            .users()
                            .get(user.getRemoteUserId())
                            .resetPassword(mapToCredentialRepresentation(user));
                    return user;

                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    private CredentialRepresentation mapToCredentialRepresentation(User user) {
        CredentialRepresentation credentialRepresentation = new CredentialRepresentation();
        credentialRepresentation.setType(CredentialRepresentation.PASSWORD);
        credentialRepresentation.setValue(user.getPassword());
        credentialRepresentation.setTemporary(false);
        return credentialRepresentation;
    }

    private String toString(Response response) throws IOException {
        if (response.bufferEntity()) {
            return IOUtils.toString((InputStream) response.getEntity(), StandardCharsets.UTF_8);
        }
        return response.toString();
    }

    private UserRepresentation mapToUserRepresentation(Tenant tenant, User user) {
        UserRepresentation userRepresentation = new UserRepresentation();
        userRepresentation.setFirstName(user.getFirstname());
        userRepresentation.setLastName(user.getLastname());
        userRepresentation.setEmail(user.getEmail());
        userRepresentation.setEnabled(true);
        userRepresentation.setUsername(user.getUsername());
        // Aucun mot de passe ici : une mise à jour n'en porte jamais (il se change par `updatePassword`), et
        // Keycloak 26 prend un `credential` SANS valeur pour un hash importé — NPE sur `getHashIterations`,
        // 500 (mesuré le 2026-10-29).
        return userRepresentation;
    }

    /**
     * À la création, le mot de passe s'il y en a un : il est facultatif au contrat (compte fédéré, mot de passe
     * posé plus tard). Avant, un `credential` sans valeur partait toujours, et `POST /users` sans mot de passe
     * rendait `USER_CREATION_FAILED`.
     */
    private static UserRepresentation withPassword(UserRepresentation userRepresentation, User user) {
        if (StringUtils.isNotBlank(user.getPassword())) {
            CredentialRepresentation credential = new CredentialRepresentation();
            credential.setType(CredentialRepresentation.PASSWORD);
            credential.setValue(user.getPassword());
            credential.setTemporary(false);
            userRepresentation.setCredentials(Lists.newArrayList(credential));
        }
        return userRepresentation;
    }


    // --- ADR 0121 : provisionnement SCIM ------------------------------------------------------------------------

    @Override
    public Mono<User> findUserByUsernameOrEmail(Tenant tenant, String username, String email) {
        return Mono
                .fromCallable(() -> {
                    UsersResource users = this.keycloakAdminClient.realms().realm(tenant.getRealm()).users();
                    Map<String, UserRepresentation> found = new LinkedHashMap<>();
                    if (StringUtils.isNotBlank(username)) {
                        users.searchByUsername(username, true).stream()
                                .filter(u -> username.equalsIgnoreCase(u.getUsername()))
                                .forEach(u -> found.put(u.getId(), u));
                    }
                    if (StringUtils.isNotBlank(email)) {
                        users.searchByEmail(email, true).stream()
                                .filter(u -> email.equalsIgnoreCase(u.getEmail()))
                                .forEach(u -> found.put(u.getId(), u));
                    }
                    if (found.size() > 1) {
                        // Deux comptes distincts portent ce nom et cette adresse : adopter l'un serait un pari.
                        log.warn("Plusieurs comptes du realm {} pour {} / {} : aucune adoption", tenant.getRealm(), username, email);
                        return null;
                    }
                    return found.values().stream().findFirst().map(KeycloakRemoteUserRegistryAdapter::toUser).orElse(null);
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<User> createProvisionedUser(Tenant tenant, User user, boolean enabled) {
        return Mono
                .fromCallable(() -> {
                    UserRepresentation representation = mapToUserRepresentation(tenant, user);
                    // Sans mot de passe (aucun `credential`) : le compte ne s'ouvre QUE par un fournisseur lié.
                    representation.setEnabled(enabled);
                    representation.setEmailVerified(StringUtils.isNotBlank(user.getEmail()));
                    try (Response response = this.keycloakAdminClient.realms().realm(tenant.getRealm()).users().create(representation)) {
                        if (response.getStatus() == 409) {
                            throw new ConflictException(StandardErrorCodes.USER_CREATION_FAILED.getError(user.getUsername()));
                        }
                        if (response.getStatus() != 201) {
                            log.error("Can not provision user {} on {}/{}, got {} ({})", user.getUsername(), tenant.getName(), tenant.getId(),
                                    response.getStatusInfo().getReasonPhrase(), toString(response));
                            throw StandardErrorCodes.USER_CREATION_FAILED.wrapAsException(user.getUsername());
                        }
                        user.setRemoteUserId(CreatedResponseUtil.getCreatedId(response));
                        return user;
                    }
                })
                .subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<Void> setEnabled(Tenant tenant, String remoteUserId, boolean enabled) {
        return Mono
                .fromRunnable(() -> {
                    UserRepresentation representation = new UserRepresentation();
                    representation.setEnabled(enabled);
                    this.keycloakAdminClient.realms().realm(tenant.getRealm()).users().get(remoteUserId).update(representation);
                })
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorMap(KeycloakRemoteApplicationRegistryAdapter::isNotFound,
                        e -> StandardErrorCodes.EXTERNAL_USER_NOT_FOUND.wrapAsException(remoteUserId))
                .then();
    }

    @Override
    public Flux<FederatedIdentityLink> findFederatedIdentities(Tenant tenant, String remoteUserId) {
        return Mono
                .fromCallable(() -> this.keycloakAdminClient.realms().realm(tenant.getRealm()).users().get(remoteUserId).getFederatedIdentity())
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorMap(KeycloakRemoteApplicationRegistryAdapter::isNotFound,
                        e -> StandardErrorCodes.EXTERNAL_USER_NOT_FOUND.wrapAsException(remoteUserId))
                .flatMapMany(Flux::fromIterable)
                .map(link -> new FederatedIdentityLink(link.getIdentityProvider(), link.getUserId(), link.getUserName()));
    }

    @Override
    public Mono<Void> linkFederatedIdentity(Tenant tenant, String remoteUserId, FederatedIdentityLink link) {
        return Mono
                .fromRunnable(() -> {
                    // L'API d'administration de Keycloak (26.7, mesuré par KeycloakScimProvisioningLiveTest) ne refuse PAS
                    // de lier une identité déjà liée à un AUTRE compte : seule l'unicité (compte, fournisseur) est tenue.
                    // Deux comptes pour la même personne de l'annuaire rendraient sa connexion ambiguë : on le refuse ici.
                    List<UserRepresentation> holders = this.keycloakAdminClient.realms().realm(tenant.getRealm()).users()
                            .search(null, null, null, null, null, link.identityProvider(), link.userId(), 0, 2, null, true);
                    if (holders.stream().anyMatch(holder -> !remoteUserId.equals(holder.getId()))) {
                        throw new ConflictException(StandardErrorCodes.FEDERATED_IDENTITY_TAKEN.getError(link.userId(), link.identityProvider()));
                    }
                    FederatedIdentityRepresentation representation = new FederatedIdentityRepresentation();
                    representation.setIdentityProvider(link.identityProvider());
                    representation.setUserId(link.userId());
                    representation.setUserName(StringUtils.defaultIfBlank(link.userName(), link.userId()));
                    try (Response response = this.keycloakAdminClient.realms().realm(tenant.getRealm()).users().get(remoteUserId)
                            .addFederatedIdentity(link.identityProvider(), representation)) {
                        if (response.getStatus() == 409) {
                            // Keycloak : « User is already linked with provider » ou identité liée à un autre compte.
                            throw new ConflictException(StandardErrorCodes.FEDERATED_IDENTITY_TAKEN.getError(link.userId(), link.identityProvider()));
                        }
                        if (response.getStatus() >= 300) {
                            log.error("Can not link user {} to {} on {}/{}, got {}", remoteUserId, link.identityProvider(),
                                    tenant.getName(), tenant.getId(), response.getStatus());
                            throw StandardErrorCodes.USER_CREATION_FAILED.wrapAsException(remoteUserId);
                        }
                    }
                })
                .subscribeOn(Schedulers.boundedElastic())
                .then();
    }

    private static User toUser(UserRepresentation response) {
        User user = new User();
        Instant created = response.getCreatedTimestamp() == null ? Instant.now() : Instant.ofEpochMilli(response.getCreatedTimestamp());
        user.setCreated(created);
        user.setUpdated(created);
        user.setUsername(response.getUsername());
        user.setEmail(response.getEmail());
        user.setFirstname(response.getFirstName());
        user.setLastname(response.getLastName());
        user.setRemoteUserId(response.getId());
        user.setMetadata(new Metadata());
        user.setOrigin("sso");
        return user;
    }
}

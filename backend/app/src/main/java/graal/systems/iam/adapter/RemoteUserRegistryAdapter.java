package graal.systems.iam.adapter;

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

import graal.systems.core.AuditLog;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.iam.FederatedIdentityLink;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;

public interface RemoteUserRegistryAdapter {

    Flux<AuditLog> getAuditLogs(Tenant tenant, User user);

    Flux<Tuple2<String, AuditLog>> getAuditLogs(Tenant tenant);

    Mono<User> findUser(Tenant tenant, String remoteUserId);

    Mono<User> createUser(Tenant tenant, User user);

    Mono<User> updateUser(Tenant tenant, User user);

    Mono<Void> deleteUser(Tenant tenant, User user);

    Mono<User> updatePassword(Tenant tenant, User user);


    /**
     * ADR 0121 : un compte existant du realm dont le nom OU l'adresse est exactement celui-ci (comparaison sans
     * casse), pour l'adopter au lieu d'en créer un double. Vide si aucun, ou si plusieurs comptes se partagent ces
     * valeurs (l'adoption serait un pari).
     */
    Mono<User> findUserByUsernameOrEmail(Tenant tenant, String username, String email);

    /**
     * ADR 0121 : un compte du realm SANS mot de passe, adresse vérifiée, actif ou non. Il ne s'ouvre que par un
     * fournisseur lié ({@link #linkFederatedIdentity}). Rend l'utilisateur avec son {@code remoteUserId}.
     */
    Mono<User> createProvisionedUser(Tenant tenant, User user, boolean enabled);

    /** Active ou désactive le compte du realm (une personne désactivée dans l'annuaire ne se connecte plus). */
    Mono<Void> setEnabled(Tenant tenant, String remoteUserId, boolean enabled);

    /** Les liens fédérés du compte. */
    Flux<FederatedIdentityLink> findFederatedIdentities(Tenant tenant, String remoteUserId);

    /**
     * Lie le compte à une identité d'un fournisseur courtier. Une identité déjà liée à un AUTRE compte du realm :
     * {@code ConflictException} {@code FEDERATED_IDENTITY_TAKEN}.
     */
    Mono<Void> linkFederatedIdentity(Tenant tenant, String remoteUserId, FederatedIdentityLink link);
}

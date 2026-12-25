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
     * ADR 0121: an existing realm account whose name OR address is exactly this one (case-insensitive
     * comparison), to adopt it instead of creating a duplicate. Empty if none, or if several accounts share these
     * values (adoption would be a gamble).
     */
    Mono<User> findUserByUsernameOrEmail(Tenant tenant, String username, String email);

    /**
     * ADR 0121: a realm account WITHOUT a password, address verified, active or not. It is only opened through a
     * linked provider ({@link #linkFederatedIdentity}). Returns the user with their {@code remoteUserId}.
     */
    Mono<User> createProvisionedUser(Tenant tenant, User user, boolean enabled);

    /** Enables or disables the realm account (a person disabled in the directory no longer logs in). */
    Mono<Void> setEnabled(Tenant tenant, String remoteUserId, boolean enabled);

    /**
     * ADR 0138: may this account sign in at this instant — it exists, it is enabled and so is its realm. An error when
     * the identity server cannot answer: the caller refuses.
     */
    Mono<Boolean> isAccountActive(Tenant tenant, String remoteUserId);

    /** The federated links of the account. */
    Flux<FederatedIdentityLink> findFederatedIdentities(Tenant tenant, String remoteUserId);

    /**
     * Links the account to an identity of a brokered provider. An identity already linked to ANOTHER account of the
     * realm:
     * {@code ConflictException} {@code FEDERATED_IDENTITY_TAKEN}.
     */
    Mono<Void> linkFederatedIdentity(Tenant tenant, String remoteUserId, FederatedIdentityLink link);
}

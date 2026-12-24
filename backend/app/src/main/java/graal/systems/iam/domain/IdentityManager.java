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
import graal.systems.core.Identity;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.date.InstantFactory;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.adapter.LocalIdentityRepositoryAdapter;
import graal.systems.iam.adapter.RemoteIdentityRegistryAdapter;
import graal.systems.iam.port.IdentityManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class IdentityManager implements IdentityManagerInputPort {

    private final InstantFactory instantFactory;
    private final LocalIdentityRepositoryAdapter localIdentityRepositoryAdapter;
    private final RemoteIdentityRegistryAdapter remoteIdentityRegistryAdapter;
    private final RbacService rbacService;
    /** The vault (ADR 0015): the Keycloak client secret is sealed in the database, opened for the domain. */
    private final TenantSecretStore tenantSecretStore;
    private final TenantAdministrators administrators;

    /** Sealing key of an identity's secret: bound to ITS id, a value copied from another does not open. */
    private static String secretKey(Identity identity) {
        return "identity:" + identity.getId();
    }

    /**
     * Opens the secret on read. The scheduler ({@code system}) needs it in clear text for its
     * {@code client_credentials} tokens; the API, for its part, only returns it in the Internal view
     * ({@code IdentityMixin}).
     */
    private Identity open(Tenant tenant, Identity identity) {
        if (identity.getSecret() != null) {
            identity.setSecret(this.tenantSecretStore.open(tenant, secretKey(identity), identity.getSecret()));
        }
        return identity;
    }

    private Identity sealed(Tenant tenant, Identity identity) {
        if (identity.getSecret() != null && !this.tenantSecretStore.isSealed(identity.getSecret())) {
            identity.setSecret(this.tenantSecretStore.seal(tenant, secretKey(identity), identity.getSecret()));
        }
        return identity;
    }

    @Override
    public Flux<Identity> findIdentities(Tenant tenant) {
        return this.localIdentityRepositoryAdapter.findIdentities(tenant)
                .filterWhen(i -> canRead(tenant, i.getId()))
                .map(i -> open(tenant, i));
    }

    @Override
    public Mono<Identity> findIdentityByName(Tenant tenant, String name) {
        return this.localIdentityRepositoryAdapter.findIdentityByName(tenant, name)
                .filterWhen(i -> canRead(tenant, i.getId()))
                .map(i -> open(tenant, i));
    }

    @Override
    public Mono<Identity> findIdentityById(Tenant tenant, String id) {
        return this.localIdentityRepositoryAdapter.findIdentityById(tenant, id)
                .filterWhen(i -> canRead(tenant, i.getId()))
                .map(i -> open(tenant, i));
    }

    /**
     * Sweep of the reads (2026-10-05): any member could read the tenant's service accounts. An
     * identity is read by whoever may read it, use it (put it on a job) or change it — a permission
     * held at tenant level (Tenant Member, Tenant Privileged, Tenant Administrator) applies to all;
     * otherwise it does not exist for the caller (filtered list, 404). The bridges go through
     * {@code InternalCall}, platform administrator.
     */
    private Mono<Boolean> canRead(Tenant tenant, String id) {
        return this.rbacService.hasAnyPermissions(tenant, List.of(
                Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN),
                Scope.of(CommonActions.IDENTITY, id, CommonActions.IDENTITY_READ),
                Scope.of(CommonActions.IDENTITY, id, CommonActions.IDENTITY_USE),
                Scope.of(CommonActions.IDENTITY, id, CommonActions.IDENTITY_EDIT)));
    }

    @Override
    public Mono<Identity> createIdentity(Tenant tenant, Identity identity) {
        Instant now = this.instantFactory.now();
        identity.setUpdated(now);
        identity.setCreated(now);
        identity.setType("internal");
        identity.setId(UUID.randomUUID().toString());
        // TODO Transaction

        // Audit of 2026-10-03: no permission was checked. /identity/create on the tenant.
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.IDENTITY_CREATE,
                Mono.defer(() -> this.remoteIdentityRegistryAdapter.createIdentity(tenant, identity)
                .onErrorStop()
                .flatMap(remoteIdentity -> {
                    // Workstream 11: the row in the database receives the SEALED secret (s_iam.identity.secret
                    // held it in clear text); the response, for its part, returns the clear text — once.
                    String plaintext = remoteIdentity.getSecret();
                    return this.localIdentityRepositoryAdapter.createIdentity(tenant, sealed(tenant, remoteIdentity))
                            // Same defect as TenantManager (J2 §4bis no. 5): the compensation was not
                            // subscribed, the Keycloak client was left orphaned. We subscribe AND propagate again.
                            .onErrorResume(error -> {
                                log.error("Local identity {} could not be saved for tenant {}/{}: removing it from Keycloak",
                                        identity.getName(), tenant.getName(), tenant.getId(), error);
                                return this.remoteIdentityRegistryAdapter.deleteIdentity(tenant, remoteIdentity)
                                        .onErrorResume(cleanup -> {
                                            log.error("Remote identity {} could not be removed: it is orphaned", identity.getId(), cleanup);
                                            return Mono.empty();
                                        })
                                        .then(Mono.error(error));
                            })
                            .map(saved -> {
                                saved.setSecret(plaintext);
                                return saved;
                            });
                })));
    }

    @Override
    public Mono<Identity> updateIdentity(Tenant tenant, Identity oldIdentity, Identity newIdentity) {
        // A PATCH goes through a JSON round trip of the OPENED identity: reseal before writing.
        return this.rbacService.doIfPermission(tenant, CommonActions.IDENTITY, oldIdentity.getId(), CommonActions.IDENTITY_EDIT,
                this.administrators.protectIdentity(tenant, oldIdentity.getId(), Mono.defer(() -> this.localIdentityRepositoryAdapter
                        .updateIdentity(tenant, sealed(tenant, newIdentity)).map(i -> open(tenant, i))))
        );
    }

    /**
     * Rotation of an identity's secret. The secret lives in two places — the Keycloak client (whose
     * {@code clientId} is the identity id) and {@code s_iam.identity.secret}, sealed (ADR 0015) —
     * and a {@code PATCH} only touches the second: this operation keeps both aligned.
     *
     * <ol>
     *   <li>the identity is read; if unknown, the result is empty (404 on the API side);</li>
     *   <li>under {@code IDENTITY_EDIT} on the identity, Keycloak regenerates the client secret —
     *       the old one is refused from that instant;</li>
     *   <li>the row in the database receives the new SEALED secret;</li>
     *   <li>the identity is returned with the new secret IN CLEAR TEXT, once only, as at
     *       creation.</li>
     * </ol>
     *
     * <p><strong>Failure of the database write after regeneration.</strong> Keycloak cannot
     * restore the old secret: there is no possible compensation. The client then carries the
     * new secret and the database the old one, which Keycloak refuses — the scheduler's {@code client_credentials}
     * tokens fail (401) until the database is realigned. The error is logged at
     * ERROR (id of the identity and tenant, never the secret) then RETURNED to the caller: no
     * silent success. The remedy is to replay the rotation, which regenerates and rewrites both.</p>
     */
    @Override
    public Mono<Identity> rotateIdentitySecret(Tenant tenant, String id) {
        return this.localIdentityRepositoryAdapter.findIdentityById(tenant, id)
                .flatMap(identity -> this.rbacService.doIfPermission(tenant, CommonActions.IDENTITY, identity.getId(), CommonActions.IDENTITY_EDIT,
                        this.administrators.protectIdentity(tenant, identity.getId(),
                                Mono.defer(() -> this.remoteIdentityRegistryAdapter.regenerateSecret(tenant, identity)
                                        .flatMap(plaintext -> {
                                            identity.setSecret(plaintext);
                                            identity.setUpdated(this.instantFactory.now());
                                            return writeThenReconcile(tenant, identity, plaintext, RECONCILE_ATTEMPTS);
                                        })))));
    }

    /** Database ← Keycloak reconciliation attempts before declaring failure. */
    static final int RECONCILE_ATTEMPTS = 5;

    /**
     * Writes {@code plaintext} (sealed) to the database, then READS BACK the secret from Keycloak: if they differ,
     * another rotation has regenerated in the meantime, and it is Keycloak's value — the only one Keycloak
     * accepts — that must end up in the database. This is repeated until the write and the re-read
     * coincide, at most {@code attempts} times.
     *
     * <p>Why not an optimistic lock on {@code updated}: the race is in KEYCLOAK. Two
     * rotations A then B regenerate; if A writes to the database last, a lock would make B fail
     * (409) and leave the database on A while Keycloak carries B — every run in 401, two
     * responses without an alert. Converging to Keycloak makes the final state right whatever the order, and
     * each caller receives the value that Keycloak really accepts (security review of 2026-09-29).</p>
     */
    private Mono<Identity> writeThenReconcile(Tenant tenant, Identity identity, String plaintext, int attempts) {
        identity.setSecret(plaintext);
        identity.setUpdated(this.instantFactory.now());
        return this.localIdentityRepositoryAdapter.updateIdentity(tenant, sealed(tenant, identity))
                .onErrorResume(error -> {
                    log.error("Secret of identity {} regenerated in Keycloak but NOT saved for tenant {}/{}: "
                                    + "Keycloak and the database are out of sync until the rotation is replayed",
                            identity.getId(), tenant.getName(), tenant.getId(), error);
                    return Mono.error(StandardErrorCodes.IDENTITY_SECRET_ROTATION_FAILED.wrapAsException(identity.getId()));
                })
                .then(this.remoteIdentityRegistryAdapter.readSecret(tenant, identity))
                .flatMap(current -> {
                    if (current.equals(plaintext)) {
                        identity.setSecret(plaintext);
                        return Mono.just(identity);
                    }
                    if (attempts <= 1) {
                        log.error("Secret of identity {} still differs between Keycloak and the database for tenant {}/{} "
                                        + "after {} reconciliations: replay the rotation",
                                identity.getId(), tenant.getName(), tenant.getId(), RECONCILE_ATTEMPTS);
                        return Mono.error(StandardErrorCodes.IDENTITY_SECRET_ROTATION_FAILED.wrapAsException(identity.getId()));
                    }
                    log.warn("Secret of identity {} changed in Keycloak during its rotation (concurrent rotation?): reconciling",
                            identity.getId());
                    return writeThenReconcile(tenant, identity, current, attempts - 1);
                });
    }

    @Override
    public Mono<Identity> deleteIdentityById(Tenant tenant, String id) {
        // Audit of 2026-10-03: NO permission was checked — any user of the tenant could delete
        // a job's identity (its Keycloak client included). /identity/delete on the identity.
        return this.localIdentityRepositoryAdapter.findIdentityById(tenant, id)
                .flatMap(identity -> this.rbacService.doIfPermission(tenant, CommonActions.IDENTITY, identity.getId(), CommonActions.IDENTITY_DELETE,
                        this.administrators.protectIdentity(tenant, identity.getId(), Mono.defer(() -> {
                            if (identity.isLocked()) {
                                return Mono.error(StandardErrorCodes.IDENTITY_LOCKED.wrapAsException(id));
                            }
                            return this.remoteIdentityRegistryAdapter.deleteIdentity(tenant, identity)
                                    .then(this.localIdentityRepositoryAdapter.deleteIdentityById(tenant, id))
                                    // Debt 17: its assignments as principal (machine token: "client",
                                    // its id) and those set ON it (Identity User…), AFTER the deletion.
                                    .then(Mono.defer(() -> this.rbacService.forgetPrincipal(tenant, "client", identity.getId())))
                                    .then(Mono.defer(() -> this.rbacService.forgetResource(tenant, CommonActions.IDENTITY, identity.getId())))
                                    .thenReturn(identity);
                        }))));
    }
}

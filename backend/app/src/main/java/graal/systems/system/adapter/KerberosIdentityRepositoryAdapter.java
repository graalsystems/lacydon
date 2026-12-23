package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.KerberosIdentity;
import graal.systems.system.KerberosRealm;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The rows of lot K2 (ADR 0114): {@code s_system.kerberos_realm} (the realms DECLARED by a tenant) and
 * {@code s_system.kerberos_identity} (the Kerberos identities of a project). Every read is scoped by the tenant, and an
 * identity by its project: an id of another tenant or project does not exist here.
 */
public interface KerberosIdentityRepositoryAdapter {

    // --- realms ------------------------------------------------------------------------------------------------------

    Flux<KerberosRealm> findRealms(String tenantId);

    Mono<KerberosRealm> findRealm(String tenantId, String realmId);

    Mono<KerberosRealm> findRealmByName(String tenantId, String name);

    /**
     * Fails with a unique violation ({@code uq_kerberos_realm_name}) when the tenant already has a realm of that name, and
     * with {@link RealmNameTaken} when its managed KDC has that realm — checked under the lock of the realm names of the
     * tenant ({@code pg_advisory_xact_lock}), the one {@code ManagedKdcRepositoryAdapter#createKdc} takes (the cross
     * uniqueness of lot K2 held under concurrency).
     */
    Mono<KerberosRealm> createRealm(KerberosRealm realm);

    /** The realm name is that of the managed KDC of the tenant (or, for a KDC, of a declared realm). */
    final class RealmNameTaken extends RuntimeException {
        public RealmNameTaken(String realm) {
            super("realm name taken: " + realm);
        }
    }

    /** The advisory lock key of the realm names of a tenant (declared realms and the managed KDC). */
    static String realmNamesLock(String tenantId) {
        return "kerberos-realm-names/" + tenantId;
    }

    /** Every field but the name and the creation; empty when the row is gone. */
    Mono<KerberosRealm> updateRealm(KerberosRealm realm);

    /** True when a row was deleted. */
    Mono<Boolean> deleteRealm(String tenantId, String realmId);

    /** The identities of the tenant that designate the realm. */
    Mono<Long> countIdentitiesOfRealm(String tenantId, String realmId);

    /** The identities of the tenant that designate the realm, every project (K2/K4 review, minor 5: who may move its KDCs). */
    Flux<KerberosIdentity> findIdentitiesOfRealm(String tenantId, String realmId);

    // --- identities ----------------------------------------------------------------------------------------------------

    Flux<KerberosIdentity> findIdentities(String tenantId, String projectId);

    Mono<KerberosIdentity> findIdentity(String tenantId, String projectId, String identityId);

    /** By id in the TENANT (the validation of a connection checks the project itself). */
    Mono<KerberosIdentity> findIdentityInTenant(String tenantId, String identityId);

    /** Fails with a unique violation ({@code uq_kerberos_identity_name}) when the project has an identity of that name. */
    Mono<KerberosIdentity> createIdentity(KerberosIdentity identity);

    /** Every field but the project and the creation; empty when the row is gone. */
    Mono<KerberosIdentity> updateIdentity(KerberosIdentity identity);

    Mono<Boolean> deleteIdentity(String tenantId, String projectId, String identityId);

    /** The connections of the tenant that designate the identity ({@code data_connection.kerberos_identity_id}). */
    Mono<Long> countConnectionsOfIdentity(String tenantId, String identityId);

    /**
     * The purge of a DELETED project: its connections (left in place by the deletion of the project) stop designating its
     * identities, then its identities go. Returns the number of identities removed.
     */
    Mono<Long> purgeProject(String tenantId, String projectId);

    /**
     * ADR 0114, K2 (PR 3) : the kvno and encryption types OBSERVED in the keytab of an identity at the launch of a run,
     * written apart (nothing else of the row changes). True when a row was updated.
     */
    Mono<Boolean> recordObservation(String tenantId, String identityId, int kvno, java.util.List<String> enctypes, java.time.Instant at);

    /**
     * The purge of a DELETED tenant (security review of #941, no. 3), just before its realms: every connection
     * of the tenant stops designating an identity, then every identity of the tenant goes — whatever happened to
     * the purge of its projects. Returns the number of identities removed.
     */
    Mono<Long> purgeTenantIdentities(String tenantId);
}

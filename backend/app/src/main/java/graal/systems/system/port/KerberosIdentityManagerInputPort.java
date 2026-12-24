package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.KerberosIdentity;
import graal.systems.system.KerberosRealm;
import graal.systems.system.Project;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.function.Function;

/**
 * The Kerberos realms of a tenant and the Kerberos identities of a project (ADR 0114, lot K2). Every write checks its right
 * BEFORE the body is read ({@code RightBeforeValidationTest}): the body is passed unread, as a {@link Mono}, or as a
 * function of the current resource for a PATCH (the handler applies the JSON Patch to the current view).
 *
 * <h2>Rights</h2>
 * <ul>
 *   <li>realms, read: {@code /tenant/admin} on the tenant, or {@code /project/edit} on at least one of its projects (the
 *       author of an identity picks its realm); write: {@code /tenant/admin};</li>
 *   <li>identities, read: {@code /project/read}; write: {@code /project/edit}, plus {@code /secret/read} on the secret of
 *       the sources keytab and password.</li>
 * </ul>
 */
public interface KerberosIdentityManagerInputPort {

    /** The declared realms, then the realm of the managed KDC as a read-only projection ({@code managed}). */
    Flux<KerberosRealm> findRealms(Tenant tenant);

    /** A declared realm, or the projection of the managed KDC under the id of the KDC; empty otherwise. */
    Mono<KerberosRealm> findRealm(Tenant tenant, String realmId);

    Mono<KerberosRealm> createRealm(Tenant tenant, Mono<Map<String, Object>> body);

    /** Empty when the realm does not exist. */
    Mono<KerberosRealm> updateRealm(Tenant tenant, String realmId, Function<KerberosRealm, Mono<Map<String, Object>>> patch);

    /** Empty when the realm does not exist. */
    Mono<Boolean> deleteRealm(Tenant tenant, String realmId);

    Flux<KerberosIdentity> findIdentities(Tenant tenant, Project project);

    /** Empty when the identity is not one of the project. */
    Mono<KerberosIdentity> findIdentity(Tenant tenant, Project project, String identityId);

    Mono<KerberosIdentity> createIdentity(Tenant tenant, Project project, Mono<Map<String, Object>> body);

    /** Empty when the identity is not one of the project. */
    Mono<KerberosIdentity> updateIdentity(Tenant tenant, Project project, String identityId,
                                          Function<KerberosIdentity, Mono<Map<String, Object>>> patch);

    /** Empty when the identity is not one of the project. */
    Mono<Boolean> deleteIdentity(Tenant tenant, Project project, String identityId);

    /**
     * The purge of a DELETED tenant (security review of #941, no. 3), WITHOUT a right check (the caller is the
     * purge of the tenant): every connection stops designating an identity, then every identity of the tenant
     * goes. Returns the number of identities removed.
     */
    default Mono<Long> internalPurgeTenantIdentities(Tenant tenant) {
        return Mono.just(0L);
    }
}

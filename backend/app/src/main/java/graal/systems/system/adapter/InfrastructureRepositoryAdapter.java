package graal.systems.system.adapter;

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

import graal.systems.system.Infrastructure;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface InfrastructureRepositoryAdapter {

    Flux<Infrastructure> findInfrastructures(Tenant tenant);

    Mono<Infrastructure> findInfrastructureById(Tenant tenant, String id);

    Mono<Infrastructure> updateInfrastructure(Tenant tenant, Infrastructure infrastructure);

    Mono<Infrastructure> createInfrastructure(Tenant tenant, Infrastructure infrastructure);

    /** {@code true} if a row was deleted; null {@code tenant} = a global infrastructure. */
    Mono<Boolean> deleteInfrastructure(Tenant tenant, Infrastructure infrastructure);

    /**
     * The OWNER tenant of the infrastructure (2026-10-23): its id for a private infrastructure, empty string for
     * a global (shared) infrastructure, empty if it does not exist. Used for the "who can set a kubeconfig" rule
     * and for run tracking, which only accepts from a private infrastructure the runs of its tenant.
     */
    Mono<String> findOwnerTenantId(String id);

    /** Workspaces, endpoints, streams and warehouses placed on this infrastructure, all tenants (2026-10-24). */
    Mono<Long> countWorkloads(String id);

    /**
     * ADR 0114, lot K3: the OTHER infrastructures (all tenants, global ones included) whose target names this
     * {@code namespace} (clear-text field of {@code target}, never another's kubeconfig) ON THE SAME CLUSTER —
     * digest {@code cluster_fingerprint} (security review of #954, minor 2), counted separately by tenant. The
     * digest of {@code infrastructure} itself: computed from its target if it can be read, otherwise that of its
     * row. A Secret of this namespace only carries a {@code cluster-secret} Kerberos identity if no other
     * infrastructure launches runs there.
     */
    Mono<graal.systems.system.KerberosClusterSecrets.NamespaceSharing> namespaceSharing(Infrastructure infrastructure, String namespace);
}

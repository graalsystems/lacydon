package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.Infrastructure;
import graal.systems.system.StandardErrorCodes;

import java.util.Optional;

/**
 * The workloads SERVED by graal-api — workspace, endpoint, stream, warehouse — on an infrastructure
 * (security review of 2026-10-24, points 1 and 7). Explicit refusal {@code INFRASTRUCTURE_WORKLOAD_UNSUPPORTED}:
 * <ul>
 *   <li>UNTRUSTED infrastructure (target written by a tenant administrator): these workloads carry
 *       secrets (tool token, administration password, keys) and graal-api relays them;</li>
 *   <li>warehouse on a target whose namespace is not {@code graal.run.namespace}: it is reached by its
 *       public address, which nothing sets up in another namespace.</li>
 * </ul>
 * <p>Workspace, endpoint and stream, for their part, follow the trusted infrastructure's namespace
 * (2026-10-26): the workspace proxy, the kernel, the endpoint relay and the stream address target {@code
 * <service>.<namespace>.svc} ({@link RelayNamespaces}). As before for {@code graal.run.namespace}, the target's
 * cluster is that of graal-api: it is the platform admin, the only one who can make an infrastructure trusted,
 * who guarantees it.</p>
 */
final class RelayedWorkloads {

    /** The workloads whose Service graal-api reaches in the infrastructure's namespace. */
    static final String MANAGED_DATABASE = "managed database";

    /** A tenant's MANAGED Kerberos KDC (lot KG1): same placement rule as a managed warehouse. */
    static final String MANAGED_KDC = "managed kerberos kdc";

    /** A MANAGED non-SQL store (ADR 0120): same placement rule as a managed warehouse. */
    static final String MANAGED_DATASTORE = "managed data store";

    static final java.util.Set<String> FOLLOW_NAMESPACE = java.util.Set.of("workspace", "endpoint", "stream", MANAGED_DATABASE, MANAGED_KDC,
            MANAGED_DATASTORE);

    private RelayedWorkloads() {
    }

    /**
     * {@link #refusal(Tenant, Infrastructure, NamespaceUtils, String)}, plus the cluster (2026-10-26): a workload
     * that graal-api REACHES (workspace, kernel, endpoint) is created only on ITS cluster ({@link
     * KubernetesClientFactory#isPlatformCluster}).
     * A stream, for its part, only serves the runs of its cluster: it does not call this check.
     */
    static Optional<InternalException> refusal(Tenant tenant, Infrastructure infrastructure, NamespaceUtils namespaces, String kind,
                                               KubernetesClientFactory clients) {
        Optional<InternalException> refused = refusal(tenant, infrastructure, namespaces, kind);
        if (refused.isPresent() || infrastructure == null || clients == null) {
            return refused;
        }
        if (infrastructure.getTarget() instanceof KubernetesTarget target && !clients.isPlatformCluster(target)) {
            return Optional.of(StandardErrorCodes.INFRASTRUCTURE_WORKLOAD_UNSUPPORTED.wrapAsException(infrastructure.getId(), kind,
                    "its cluster is not graal-api's (another certificate authority): graal-api cannot reach a served workload there"));
        }
        return Optional.empty();
    }

    /**
     * A MANAGED warehouse (ADR 0100): on top of {@link #refusal(Tenant, Infrastructure, NamespaceUtils, String)},
     * it needs a namespace of its OWN for the infrastructure, never {@code graal-run} (where rule 9 forbids any
     * Secret): an infrastructure without its own namespace would fall back to {@code graal-run}.
     */
    static Optional<InternalException> managedDatabaseRefusal(Tenant tenant, Infrastructure infrastructure, NamespaceUtils namespaces) {
        return managedRefusal(tenant, infrastructure, namespaces, MANAGED_DATABASE);
    }

    /** {@link #managedDatabaseRefusal} for another managed tenant workload ({@link #MANAGED_KDC}), named in the refusal. */
    static Optional<InternalException> managedRefusal(Tenant tenant, Infrastructure infrastructure, NamespaceUtils namespaces, String kind) {
        Optional<InternalException> refused = refusal(tenant, infrastructure, namespaces, kind);
        if (refused.isPresent() || infrastructure == null) {
            return refused;
        }
        if (!(infrastructure.getTarget() instanceof KubernetesTarget target)) {
            return Optional.of(StandardErrorCodes.INFRASTRUCTURE_WORKLOAD_UNSUPPORTED.wrapAsException(infrastructure.getId(), kind,
                    "the infrastructure is not a Kubernetes cluster"));
        }
        if (!"private".equals(infrastructure.getType())) {
            return Optional.of(StandardErrorCodes.INFRASTRUCTURE_WORKLOAD_UNSUPPORTED.wrapAsException(infrastructure.getId(), kind,
                    "the infrastructure is shared between tenants (no tenant_id): a managed database goes in a namespace owned by the tenant"));
        }
        String own = NamespaceUtils.targetNamespace(target);
        if (own == null || own.isBlank()) {
            return Optional.of(StandardErrorCodes.INFRASTRUCTURE_WORKLOAD_UNSUPPORTED.wrapAsException(infrastructure.getId(), kind,
                    "the infrastructure has no namespace of its own: a managed database is never deployed in the run namespace"));
        }
        if (own.equals(namespaces.getRunNamespace(tenant)) || namespaces.isRunNamespace(own)) {
            return Optional.of(StandardErrorCodes.INFRASTRUCTURE_WORKLOAD_UNSUPPORTED.wrapAsException(infrastructure.getId(), kind,
                    "namespace " + own + " is the run namespace: no Secret goes there"));
        }
        return Optional.empty();
    }

    static Optional<InternalException> refusal(Tenant tenant, Infrastructure infrastructure, NamespaceUtils namespaces, String kind) {
        if (infrastructure == null) {
            return Optional.empty();
        }
        if (!infrastructure.isTrusted()) {
            return Optional.of(StandardErrorCodes.INFRASTRUCTURE_WORKLOAD_UNSUPPORTED.wrapAsException(infrastructure.getId(), kind,
                    "its cluster is controlled by the tenant (trusted = false): no secret goes there and graal-api does not relay to it"));
        }
        String own = infrastructure.getTarget() instanceof KubernetesTarget target ? NamespaceUtils.targetNamespace(target) : null;
        if (own != null && namespaces.isPlatformOrSystemNamespace(own)) {
            return Optional.of(StandardErrorCodes.INFRASTRUCTURE_WORKLOAD_UNSUPPORTED.wrapAsException(infrastructure.getId(), kind,
                    "namespace " + own + " is the platform's or a system namespace: no served workload there"));
        }
        if (FOLLOW_NAMESPACE.contains(kind)) {
            return Optional.empty();
        }
        String platform = namespaces.getRunNamespace(tenant);
        if (own != null && !own.equals(platform)) {
            return Optional.of(StandardErrorCodes.INFRASTRUCTURE_WORKLOAD_UNSUPPORTED.wrapAsException(infrastructure.getId(), kind,
                    "graal-api relays to the platform run namespace (" + platform + ") only, not to namespace " + own));
        }
        return Optional.empty();
    }
}

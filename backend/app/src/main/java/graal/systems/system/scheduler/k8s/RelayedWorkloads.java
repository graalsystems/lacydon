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
 * Les charges SERVIES par graal-api — espace de travail, endpoint, flux, entrepôt — sur une infrastructure
 * (revue sécurité du 2026-10-24, points 1 et 7). Refus nommé {@code INFRASTRUCTURE_WORKLOAD_UNSUPPORTED} :
 * <ul>
 *   <li>infrastructure NON fiable (cible écrite par un administrateur de locataire) : ces charges portent
 *       des secrets (jeton d'outil, mot de passe d'administration, clés) et graal-api les relaie ;</li>
 *   <li>entrepôt sur une cible dont le namespace n'est pas {@code graal.run.namespace} : il est joint par son
 *       adresse publique, que rien ne pose dans un autre namespace.</li>
 * </ul>
 * <p>Espace, endpoint et flux, eux, suivent le namespace de l'infrastructure fiable (2026-10-26) : le proxy des
 * espaces, le noyau, le relais des endpoints et l'adresse des flux visent {@code <service>.<namespace>.svc}
 * ({@link RelayNamespaces}). Comme avant pour {@code graal.run.namespace}, le cluster de la cible est celui de
 * graal-api : c'est l'admin plateforme, seul à rendre une infrastructure fiable, qui le garantit.</p>
 */
final class RelayedWorkloads {

    /** Les charges dont graal-api joint le Service dans le namespace de l'infrastructure. */
    static final String MANAGED_DATABASE = "managed database";

    /** Le KDC Kerberos GÉRÉ d'un locataire (lot KG1) : même règle de lieu qu'un entrepôt géré. */
    static final String MANAGED_KDC = "managed kerberos kdc";

    /** Un magasin GÉRÉ non SQL (ADR 0120) : même règle de lieu qu'un entrepôt géré. */
    static final String MANAGED_DATASTORE = "managed data store";

    static final java.util.Set<String> FOLLOW_NAMESPACE = java.util.Set.of("workspace", "endpoint", "stream", MANAGED_DATABASE, MANAGED_KDC,
            MANAGED_DATASTORE);

    private RelayedWorkloads() {
    }

    /**
     * {@link #refusal(Tenant, Infrastructure, NamespaceUtils, String)}, plus le cluster (2026-10-26) : une charge que
     * graal-api JOINT (espace, noyau, endpoint) ne se crée que sur SON cluster ({@link KubernetesClientFactory#isPlatformCluster}).
     * Un flux, lui, ne sert que les runs de son cluster : il n'appelle pas ce contrôle.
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
     * Un entrepôt GÉRÉ (ADR 0100) : en plus de {@link #refusal(Tenant, Infrastructure, NamespaceUtils, String)}, il lui faut un
     * namespace PROPRE à l'infrastructure, jamais {@code graal-run} (où la règle 9 interdit tout Secret) : une infrastructure
     * sans namespace propre retomberait dans {@code graal-run}.
     */
    static Optional<InternalException> managedDatabaseRefusal(Tenant tenant, Infrastructure infrastructure, NamespaceUtils namespaces) {
        return managedRefusal(tenant, infrastructure, namespaces, MANAGED_DATABASE);
    }

    /** {@link #managedDatabaseRefusal} pour une autre charge gérée du locataire ({@link #MANAGED_KDC}), nommée dans le refus. */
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

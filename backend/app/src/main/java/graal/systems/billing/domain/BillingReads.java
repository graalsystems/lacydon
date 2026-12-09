package graal.systems.billing.domain;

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

import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Qui lit les usages et les coûts (2026-10-05, dette MOYENNE de ReadsRequireAPermissionTest : tout membre lisait
 * la facturation de tous les projets du locataire).
 * <ul>
 *   <li>le locataire entier : {@code /tenant/admin} ;</li>
 *   <li>une ressource : qui peut la lire ({@code /project/read}, {@code /job/read}, {@code /workflow/read}),
 *       ou l'administrateur du locataire.</li>
 * </ul>
 * L'administrateur de la plateforme et les appels internes (bridges) passent, comme partout ({@code RbacService}).
 */
final class BillingReads {

    private BillingReads() {
    }

    static Scope tenantAdmin(Tenant tenant) {
        return Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN);
    }

    static <T> Flux<T> asTenantAdministrator(RbacService rbac, Tenant tenant, Flux<T> work) {
        return rbac.doIfAnyPermissions(tenant, List.of(tenantAdmin(tenant)), work);
    }

    static <T> Mono<T> asTenantAdministrator(RbacService rbac, Tenant tenant, Mono<T> work) {
        return rbac.doIfAnyPermissions(tenant, List.of(tenantAdmin(tenant)), work);
    }

    /** Les dimensions d'usage ({@code project_id}, {@code job_id}, {@code workflow_id}) → qui peut les lire. */
    static List<Scope> readersOf(Tenant tenant, Map<String, String> dimensions) {
        List<Scope> scopes = new ArrayList<>();
        scopes.add(tenantAdmin(tenant));
        if (dimensions.get("project_id") != null) {
            scopes.add(Scope.of(CommonActions.PROJECT, dimensions.get("project_id"), CommonActions.PROJECT_READ));
        }
        if (dimensions.get("job_id") != null) {
            scopes.add(Scope.of(CommonActions.JOB, dimensions.get("job_id"), CommonActions.JOB_READ));
        }
        if (dimensions.get("workflow_id") != null) {
            scopes.add(Scope.of(CommonActions.WORKFLOW, dimensions.get("workflow_id"), CommonActions.WORKFLOW_READ));
        }
        return scopes;
    }
}

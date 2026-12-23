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
 * Who reads usage and costs (2026-10-05, MEDIUM debt of ReadsRequireAPermissionTest: any member could read
 * the billing of all the tenant's projects).
 * <ul>
 *   <li>the whole tenant: {@code /tenant/admin};</li>
 *   <li>a resource: whoever can read it ({@code /project/read}, {@code /job/read}, {@code /workflow/read}),
 *       or the tenant administrator.</li>
 * </ul>
 * The platform administrator and internal calls (bridges) pass, as everywhere ({@code RbacService}).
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

    /** The usage dimensions ({@code project_id}, {@code job_id}, {@code workflow_id}) → who can read them. */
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

package graal.systems.iam.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.iam.adapter.RoleRepositoryAdapter;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/** For the tests whose targets are ordinary accounts: the real rule, on mocks that give nobody the tenant. */
final class NobodyAdministers {

    private NobodyAdministers() {
    }

    static TenantAdministrators of(RbacService rbac) {
        Mockito.when(rbac.hasPermission(any(Tenant.class), any(Scope.class), anyString(), anyString())).thenReturn(Mono.just(false));
        RoleRepositoryAdapter roles = Mockito.mock(RoleRepositoryAdapter.class);
        Mockito.when(roles.findGroupIdsForUser(any(), anyString())).thenReturn(Flux.empty());
        return new TenantAdministrators(rbac, roles);
    }
}

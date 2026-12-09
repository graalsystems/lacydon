package graal.systems.support.adapter;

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
import graal.systems.core.User;
import reactor.core.publisher.Mono;

public interface RoleAssignmentRepositoryAdapter {

    Mono<Void> createTenantAdminRoleAssignment(Tenant tenant, User user);
}

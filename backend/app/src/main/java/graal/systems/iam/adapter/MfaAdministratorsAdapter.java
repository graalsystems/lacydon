package graal.systems.iam.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;

/** F8.8 (2026-10-11): the Keycloak accounts of the Tenant Administrators of a tenant. */
public interface MfaAdministratorsAdapter {

    /** The {@code remote_user_id}s of the users who hold the Tenant Administrator role on the tenant. */
    Flux<String> findAdministratorAccounts(Tenant tenant);
}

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

/** F8.8 (2026-10-11) : les comptes Keycloak des Tenant Administrators d'un locataire. */
public interface MfaAdministratorsAdapter {

    /** Les {@code remote_user_id} des utilisateurs qui portent le role Tenant Administrator sur le locataire. */
    Flux<String> findAdministratorAccounts(Tenant tenant);
}

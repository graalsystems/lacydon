package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.SecretStoreSettings;
import reactor.core.publisher.Mono;

/** A tenant's external vault, one row per tenant ({@code s_system.secret_store}, ADR 0095). */
public interface SecretStoreRepositoryAdapter {

    Mono<SecretStoreSettings> findByTenant(String tenantId);

    /** Creates or replaces the tenant's row. */
    Mono<SecretStoreSettings> save(SecretStoreSettings settings);

    /** True if a row was deleted. */
    Mono<Boolean> deleteByTenant(String tenantId);
}

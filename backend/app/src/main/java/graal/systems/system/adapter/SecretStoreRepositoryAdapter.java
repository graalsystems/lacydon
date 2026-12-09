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

/** Le coffre externe d'un locataire, une ligne par locataire ({@code s_system.secret_store}, ADR 0095). */
public interface SecretStoreRepositoryAdapter {

    Mono<SecretStoreSettings> findByTenant(String tenantId);

    /** Crée ou remplace la ligne du locataire. */
    Mono<SecretStoreSettings> save(SecretStoreSettings settings);

    /** Vrai si une ligne a été supprimée. */
    Mono<Boolean> deleteByTenant(String tenantId);
}

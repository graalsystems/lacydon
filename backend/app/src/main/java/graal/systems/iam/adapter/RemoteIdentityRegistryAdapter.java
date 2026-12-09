package graal.systems.iam.adapter;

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

import graal.systems.core.Identity;
import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

public interface RemoteIdentityRegistryAdapter {

    Mono<Identity> createIdentity(Tenant tenant, Identity Identity);

    Mono<Void> deleteIdentity(Tenant tenant, Identity Identity);

    /**
     * Fait regenerer par le fournisseur d'identite le secret du client de l'identite et rend le
     * NOUVEAU secret, en clair. L'ancien est refuse des le retour de l'appel.
     */
    Mono<String> regenerateSecret(Tenant tenant, Identity identity);

    /** Le secret que Keycloak porte MAINTENANT pour ce client : sert à réconcilier la base après une rotation. */
    Mono<String> readSecret(Tenant tenant, Identity identity);

}

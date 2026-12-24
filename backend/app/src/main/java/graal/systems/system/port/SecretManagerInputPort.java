package graal.systems.system.port;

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

import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

public interface SecretManagerInputPort {

    Flux<Secret> findSecrets(Tenant tenant);

    Mono<Secret> findSecretById(Tenant tenant, String id);

    /**
     * The secret WITHOUT opening its value ({@code data} stays in its stored form): what the API reads, which
     * never returns the value. So it does not depend on the tenant's external vault (ADR 0095). Same permissions as
     * {@link #findSecretById}.
     */
    default Mono<Secret> findSecretMetadataById(Tenant tenant, String id) {
        return findSecretById(tenant, id);
    }

    Mono<Secret> createSecret(Tenant tenant, Secret secret);

    Mono<Secret> deleteSecretById(Tenant tenant, String id);

    Mono<Secret> updateSecret(Tenant tenant, Secret oldSecret, Secret newSecret);

    Flux<Secret> findSecretsByIds(Tenant tenant, List<String> ids);

    /**
     * The value of a secret HELD by the platform ({@link graal.systems.system.HeldSecrets}: the root key of a
     * managed KDC), which {@link #findSecretById} and {@link #findSecretsByIds} refuse to every caller. Without
     * permission check: reserved for the manager that created it, which checks its own beforehand. Empty if the
     * secret does not exist or is not held.
     */
    Mono<Secret> internalOpenHeldSecret(Tenant tenant, String id);

    /** Removes a secret held by the platform, which {@link #deleteSecretById} refuses. Same reservations. */
    Mono<Secret> internalDeleteHeldSecret(Tenant tenant, String id);
}

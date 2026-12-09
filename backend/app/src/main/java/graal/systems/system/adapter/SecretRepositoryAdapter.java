package graal.systems.system.adapter;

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

public interface SecretRepositoryAdapter {

    Flux<Secret> findSecrets(Tenant tenant);

    Mono<Secret> findSecretById(Tenant tenant, String id);

    Mono<Secret> createSecret(Tenant tenant, Secret secret);

    Mono<Void> deleteSecret(Tenant tenant, Secret secret);

    Flux<Secret> findSecretsByIds(Tenant tenant, List<String> ids);

    Mono<Secret> updateSecret(Tenant tenant, Secret secret);

    /**
     * Remplace la valeur STOCKÉE d'un secret si elle vaut encore {@code expected} (ADR 0095, migration entre la base
     * et le coffre externe) : une écriture concurrente gagne. Vrai si la ligne a été écrite.
     */
    Mono<Boolean> replaceData(Tenant tenant, String id, String expected, String replacement);

    /** Combien de valeurs stockées commencent par {@code prefix}, et combien non (ADR 0095). */
    Mono<long[]> countData(Tenant tenant, String prefix);
}

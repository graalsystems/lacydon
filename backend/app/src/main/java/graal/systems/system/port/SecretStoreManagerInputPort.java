package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * Le coffre externe des secrets d'un locataire (ADR 0095) : {@code /secret-store}. Chaque opération exige
 * {@code /tenant/admin} sur le locataire AVANT de lire le corps. Les réponses sont les objets du contrat
 * ({@code SecretStore}, {@code SecretStoreCheck}, {@code SecretStoreMigration}), en clés {@code snake_case}.
 */
public interface SecretStoreManagerInputPort {

    Mono<Map<String, Object>> find(Tenant tenant);

    Mono<Map<String, Object>> update(Tenant tenant, Mono<Map<String, Object>> body);

    /** Vide si le locataire n'a pas de coffre externe (404). */
    Mono<Boolean> delete(Tenant tenant);

    Mono<Map<String, Object>> check(Tenant tenant);

    Mono<Map<String, Object>> migrate(Tenant tenant, Mono<Map<String, Object>> body);
}

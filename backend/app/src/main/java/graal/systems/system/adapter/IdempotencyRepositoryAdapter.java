package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.IdempotentCreation.Claim;
import reactor.core.publisher.Mono;

import java.time.Instant;

/** Le stockage des clés d'idempotence ({@code s_system.idempotency_key}). */
public interface IdempotencyRepositoryAdapter {

    /** Réserve la clé ; {@code false} si elle l'est déjà (par n'importe qui, en cours ou terminée). Atomique. */
    Mono<Boolean> claim(Claim claim);

    /** La réservation de cette clé, ou vide. */
    Mono<Claim> find(String tenantId, String principalId, String operation, String key);

    /**
     * Reprend une réservation abandonnée (sa requête n'a rien créé et n'a plus de raison d'aboutir) : nouvel
     * identifiant, nouvelle date, seulement si la ligne est encore celle qu'on a lue. {@code false} : quelqu'un
     * l'a reprise avant.
     */
    Mono<Boolean> reclaim(Claim stale, String newResourceId, Instant now);

    /** Libère la réservation de {@code resourceId} (la création a échoué : la clé redevient utilisable). */
    Mono<Void> release(Claim claim);

    /** Retire les réservations du locataire plus vieilles que {@code cutoff}. */
    Mono<Long> purgeBefore(String tenantId, Instant cutoff);
}

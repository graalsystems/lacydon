package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;

/**
 * La file des purges de tables (ADR 0117, #446) : {@code s_system.iceberg_table_purge}. Une ligne par table
 * supprimée dont les fichiers restent à effacer. Prise sous bail par UNE réplique ; une seule purge en cours
 * par locataire.
 */
public interface IcebergPurgeStore {

    /** Une table à purger : ce que graal-api a relu dans Polaris AVANT de la supprimer. */
    record Purge(String id, String tenantId, String table, String metadataLocation, String location, String requestedBy,
                 Instant requestedAt, int attempts) {
    }

    /** Met une purge en file ; rend son identifiant. */
    Mono<String> enqueue(String tenantId, String table, String metadataLocation, String location, String requestedBy, Instant now);

    /**
     * Prend la plus ancienne purge due, pour {@code lease}, sauf si son locataire en a déjà une en cours (bail
     * vivant) : un locataire qui purge mille tables n'en fait qu'une à la fois. Vide : rien à faire.
     */
    Mono<Purge> claim(Instant now, Duration lease);

    /** Prolonge le bail et note l'avancement (objets supprimés jusque-là). */
    Mono<Void> renew(String id, Instant now, Duration lease, long deletedObjects);

    /** Purge terminée : {@code done}, bail rendu. */
    Mono<Void> complete(String id, Instant now, long deletedObjects, long skippedObjects);

    /** Échec : reprise à {@code nextAttemptAt}, ou {@code failed} si {@code terminal}. */
    Mono<Void> fail(String id, Instant now, Instant nextAttemptAt, String error, boolean terminal);
}

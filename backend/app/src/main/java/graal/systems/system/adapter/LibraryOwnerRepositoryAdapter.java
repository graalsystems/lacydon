package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Mono;

import java.time.Instant;

/**
 * Qui a envoyé une bibliothèque ({@code s_system.library_owner}, dette 59). Une bibliothèque envoyée
 * avant ce registre n'a pas de propriétaire.
 */
public interface LibraryOwnerRepositoryAdapter {

    Mono<Void> recordOwner(String tenantId, String libraryId, String owner, Instant created);

    /** Le propriétaire, ou vide s'il n'est pas enregistré. */
    Mono<String> findOwner(String tenantId, String libraryId);

    Mono<Void> forget(String tenantId, String libraryId);
}

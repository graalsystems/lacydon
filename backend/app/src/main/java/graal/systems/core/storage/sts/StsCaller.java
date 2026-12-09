package graal.systems.core.storage.sts;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * UN appel {@code AssumeRole}, BLOQUANT ([ADR 0101]). Seul {@link RunStorageCredentials} l'appelle, derrière son
 * cache, son plafond et son disjoncteur : personne d'autre n'adresse le STS.
 */
public interface StsCaller {

    /**
     * @param sessionName     {@code [\w+=,.@-]}, 2 à 64 caractères
     * @param sessionPolicy   la politique de session (JSON, ≤ {@link SessionPolicy#MAX_BYTES} octets)
     * @param durationSeconds la durée demandée (≥ 900)
     * @throws RunStorageCredentialsException {@code DENIED} sur un refus du STS, {@code UNAVAILABLE} ou
     *                                        {@code THROTTLED} sur une panne
     */
    TemporaryCredentials assumeRole(String sessionName, String sessionPolicy, int durationSeconds);
}

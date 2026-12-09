package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * L'état de la ressource s'oppose à la demande (lot L2, 2026-10-21) : trop de runs actifs pour un workflow
 * ({@code workflow_concurrency}), run à rejouer pas encore terminé ({@code workflow_run_not_finished}).
 * {@code RefusalStatus} la sort en <strong>409</strong>, avec le code nommé de l'erreur : la demande est
 * valide, c'est le moment qui ne l'est pas.
 */
public class ConflictException extends InternalException {

    public ConflictException(Error error) {
        super(error);
    }
}

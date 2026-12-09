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
 * Un refus de POLITIQUE : l'appelant est authentifié et sa demande est valide, mais la politique qui le gouverne
 * (garde-fous de calcul d'une politique d'agent, 2026-12-05) l'interdit. {@code RefusalStatus} la sort en
 * <strong>403</strong> avec le code nommé de l'erreur ({@code AGENT_*}), qui dit quelle borne est en cause.
 * Distinct de {@code UNAUTHORIZED} (droit RBAC manquant) : ce n'est pas un droit qu'on peut se faire accorder en
 * changeant de rôle, c'est une borne que seul l'administrateur de la politique relève.
 */
public class ForbiddenException extends InternalException {

    public ForbiddenException(Error error) {
        super(error);
    }
}

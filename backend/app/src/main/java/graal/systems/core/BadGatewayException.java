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
 * Un service EXTERNE choisi par le locataire ne répond pas comme il faut — son coffre de secrets (ADR 0095,
 * 2026-10-27) : injoignable, identifiants refusés, valeur disparue. {@code RefusalStatus} la sort en
 * <strong>502</strong>, avec le code nommé de l'erreur ({@code SECRET_STORE_UNAVAILABLE}…) : ni une erreur de
 * l'appelant (400), ni une panne de graal (500), ni un service interne de la plateforme (503).
 */
public class BadGatewayException extends InternalException {

    public BadGatewayException(Error error) {
        super(error);
    }
}

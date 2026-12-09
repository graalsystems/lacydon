package graal.systems.support;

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

import graal.systems.core.Error;
import graal.systems.core.InternalException;
import lombok.AllArgsConstructor;
import lombok.Getter;

@Getter
@AllArgsConstructor
public enum StandardErrorCodes {
    TENANT_NOT_FOUND("TENANT_NOT_FOUND", "Tenant %s doesn't exist"),
    TICKET_NOT_FOUND("TICKET_NOT_FOUND", "Ticket %s doesn't exist"),
    MISSING_PARAMETER("MISSING_PARAMETER", "Parameter %s is mandatory"),
    INVALID_CHALLENGE("INVALID_CHALLENGE", "%s"),
    /** Un moyen de paiement que l'inscription ne sait pas porter (carte, PayPal : après l'inscription, depuis la console). */
    PAYMENT_METHOD_NOT_ACCEPTED("PAYMENT_METHOD_NOT_ACCEPTED", "Payment method %s is not accepted at subscription: %s"),
    /** Un mandat SEPA déclaré à l'inscription qui ne peut pas être signé (IBAN invalide, IBAN perdu). */
    MANDATE_INVALID("MANDATE_INVALID", "Invalid SEPA mandate: %s"),
    /** {@code POST /client-errors} : corps mal formé, champ inconnu, valeur hors format (2026-10-19). */
    CLIENT_ERROR_INVALID("CLIENT_ERROR_INVALID", "%s"),
    /** {@code POST /client-errors} : corps au-delà de la borne (413). */
    CLIENT_ERROR_TOO_LARGE("CLIENT_ERROR_TOO_LARGE", "Client error report exceeds %s bytes"),
    /** {@code POST /client-errors} : débit par utilisateur dépassé (429, {@code Retry-After}). */
    CLIENT_ERROR_RATE_LIMITED("CLIENT_ERROR_RATE_LIMITED", "Too many client error reports, retry after %s seconds"),
    UNKNOWN("UNKNOWN", "Unknown error");

    private final String code;
    private final String message;

    public Error getError(String... args) {
        Error error = new Error();
        error.setCode(this.getCode());
        error.setMessage(this.getMessage().formatted(args));
        return error;
    }

    public InternalException wrapAsException(String... args) {
        Error error =  getError(args);
        return new InternalException(error);
    }
}

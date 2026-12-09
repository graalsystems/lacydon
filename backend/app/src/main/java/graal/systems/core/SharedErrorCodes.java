package graal.systems.core;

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

import lombok.Getter;

@Getter
public enum SharedErrorCodes {

    G_UNAUTHORIZED("UNAUTHORIZED", "You are not authorized to realize this operation."),
    UNAUTHORIZED("UNAUTHORIZED", "You are not authorized to realize this operation. You need at one of the following action: %s"),
    MISSING_PARAMETER("MISSING_PARAMETER", "Parameter %s is mandatory", true),
    WRONG_TYPE_PARAMETER("WRONG_TYPE_PARAMETER", "Parameter %s is expected to be %s, got value: %s", true),
    TENANT_CONFIGURATION_ERROR("TENANT_CONFIGURATION_ERROR", "Tenant is misconfigured"),
    INFRASTRUCTURE_CONFIGURATION_ERROR("INFRASTRUCTURE_CONFIGURATION_ERROR", "Infrastructure is misconfigured: %s"),
    /** 400 : un JSON Patch qui ne s'applique pas au document (chemin absent, test échoué). */
    INVALID_PATCH("INVALID_PATCH", "The patch can not be applied: %s"),
    /** 503 : la base n'a pas pu servir à temps (verrou tenu, pool épuisé) ; à réessayer. */
    DATABASE_BUSY("DATABASE_BUSY", "The database is busy (%s): retry later"),
    /** 504 : une requête a dépassé statement_timeout. */
    DATABASE_TIMEOUT("DATABASE_TIMEOUT", "A database query took too long and was cancelled"),
    UNKNOWN("UNKNOWN", "Unknown error");

    private final String code;
    private final String message;

    /**
     * Vrai quand le premier argument du message EST le nom du champ fautif. Ces codes-la peuvent
     * donc remplir {@code Error.errors} tout seuls — S3, arbitrage 1 du contrat.
     */
    private final boolean firstArgumentIsField;

    SharedErrorCodes(String code, String message) {
        this(code, message, false);
    }

    SharedErrorCodes(String code, String message, boolean firstArgumentIsField) {
        this.code = code;
        this.message = message;
        this.firstArgumentIsField = firstArgumentIsField;
    }

    public Error getError(String... args) {
        Error error = new Error();
        error.setCode(this.getCode());
        error.setMessage(this.getMessage().formatted((Object[]) args));
        if (this.firstArgumentIsField && args.length > 0) {
            error.withFieldError(args[0]);
        }
        return error;
    }

    public InternalException wrapAsException(String... args) {
        Error error = getError(args);
        return new InternalException(error);
    }
}

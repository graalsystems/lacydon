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
    /** 400: a JSON Patch that does not apply to the document (missing path, failed test). */
    INVALID_PATCH("INVALID_PATCH", "The patch can not be applied: %s"),
    /** 503: the database could not serve in time (lock held, pool exhausted); retry. */
    DATABASE_BUSY("DATABASE_BUSY", "The database is busy (%s): retry later"),
    /** 504: a query exceeded statement_timeout. */
    DATABASE_TIMEOUT("DATABASE_TIMEOUT", "A database query took too long and was cancelled"),
    /** 409: a pass of the rotation of the root key already runs on this replica. */
    SECRETS_ROTATION_RUNNING("SECRETS_ROTATION_RUNNING", "A rotation of the root key is already running: ask again in a moment"),
    UNKNOWN("UNKNOWN", "Unknown error");

    private final String code;
    private final String message;

    /**
     * True when the first argument of the message IS the name of the faulty field. Those codes can
     * therefore fill {@code Error.errors} on their own — S3, decision 1 of the contract.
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

package graal.systems.code;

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
    MISSING_PARAMETER("MISSING_PARAMETER", "Parameter %s is mandatory"),
    NOT_IMPLEMENTED("NOT_IMPLEMENTED", "Not implemented"),
    LANGUAGE_CONFIGURATION_ERROR("LANGUAGE_CONFIGURATION_ERROR", "Source %s or destination %s not supported"),

    INVALID_DEFINITION("INVALID_DEFINITION", "%s"),
    RUN_NOT_FOUND("RUN_NOT_FOUND", "Run id %s for job id %s doesn't exist"),
    UNAUTHORIZED("UNAUTHORIZED", "Not authorized, %s required"),
    TEMPLATE_NOT_FOUND("TEMPLATE_NOT_FOUND", "Template %s (version %s) doesn't exist"),
    TEMPLATE_INVALID_VALUES("TEMPLATE_INVALID_VALUES", "Invalid values for template %s: %s"),
    TASK_ACTION_INVALID("TASK_ACTION_INVALID", "Invalid task action: %s"),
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

package graal.systems.meta;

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
    LAYER_NOT_FOUND("LAYER_NOT_FOUND", "Layer not found"),
    DATABASE_NOT_FOUND("DATABASE_NOT_FOUND", "Database not found"),
    TABLE_NOT_FOUND("TABLE_NOT_FOUND", "Table not found"),
    FIELD_NOT_FOUND("FIELD_NOT_FOUND", "Field not found"),
    MISSING_PARAMETER("MISSING_PARAMETER", "Parameter %s is mandatory"),
    NOT_IMPLEMENTED("NOT_IMPLEMENTED", "Not implemented"),
    UNAUTHORIZED("UNAUTHORIZED", "Not authorized, %s required"),
    UNKNOWN("UNKNOWN", "Unknown error"),
    // ADR 0135: maintenance of lake tables.
    TABLE_MAINTENANCE_NOT_FOUND("TABLE_MAINTENANCE_NOT_FOUND", "Maintenance not found"),
    // 2026-10-19: the governance layer.
    TABLE_WITHOUT_ENGINE("TABLE_WITHOUT_ENGINE", "Table %s has no engine reference (only tables of the engine catalog have snapshots, statistics and a preview)"),
    LAYER_NOT_SYNCHRONIZED("LAYER_NOT_SYNCHRONIZED", "Layer %s is not synchronized with an engine catalog (only the iceberg layer is)"),
    GLOSSARY_TERM_NOT_FOUND("GLOSSARY_TERM_NOT_FOUND", "Glossary term not found"),
    GLOSSARY_TERM_ALREADY_EXISTS("GLOSSARY_TERM_ALREADY_EXISTS", "A glossary term named %s exists"),
    INVALID_GOVERNANCE("INVALID_GOVERNANCE", "Invalid %s: %s"),
    // 2026-10-20 (catalog security review): the technical names of the layers held by the platform.
    LAYER_NAME_RESERVED("LAYER_NAME_RESERVED", "Layer technical name %s is reserved for the platform"),
    // 2026-10-20: the report of a failed synchronization no longer carries the exception message.
    SYNCHRONIZATION_FAILED("SYNCHRONIZATION_FAILED", "Synchronization with the engine catalog failed");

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

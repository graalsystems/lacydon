package graal.systems.firewall;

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

    FIREWALL_RULE_NOT_FOUND("FIREWALL_RULE_NOT_FOUND", "Firewall rule %s doesn't exist"),
    TENANT_NOT_FOUND("TENANT_NOT_FOUND", "Tenant %s doesn't exist"),
    IDENTITY_NOT_FOUND("IDENTITY_NOT_FOUND", "Identity %s doesn't exist"),
    IDENTITY_LOCKED("IDENTITY_LOCKED", "Identity %s is locked"),
    GROUP_NOT_FOUND("GROUP_NOT_FOUND", "Group %s doesn't exist"),
    GROUP_LOCKED("GROUP_LOCKED", "Group %s is locked"),
    USER_NOT_FOUND("USER_NOT_FOUND", "User %s doesn't exist"),
    USER_LOCKED("USER_LOCKED", "User %s is locked"),
    ROLE_NOT_FOUND("ROLE_NOT_FOUND", "Role %s doesn't exist"),
    INTERNAL_ROLE("INTERNAL_ROLE", "Can not delete internal role %s"),
    ASSIGNMENT_NOT_FOUND("ASSIGNMENT_NOT_FOUND", "Assignment %s doesn't exist"),
    EXTERNAL_USER_NOT_FOUND("EXTERNAL_USER_NOT_FOUND", "External user %s doesn't exist"),
    IDENTITY_CREATION_FAILED("IDENTITY_CREATION_FAILED", "Can not create the identity %s"),
    IDENTITY_DELETION_FAILED("IDENTITY_DELETION_FAILED", "Can not delete the identity %s"),
    USER_CREATION_FAILED("USER_CREATION_FAILED", "Can not create the user %s"),
    USER_DELETION_FAILED("USER_DELETION_FAILED", "Can not delete the user %s"),
    AUTH_ERROR("AUTH_ERROR", "Unable to authenticate");

    private final String code;
    private final String message;

    public Error getError(String... args) {
        Error error = new Error();
        error.setCode(this.getCode());
        error.setMessage(this.getMessage().formatted(args));
        return error;
    }

    public InternalException wrapAsException(String... args) {
        Error error = getError(args);
        return new InternalException(error);
    }
}

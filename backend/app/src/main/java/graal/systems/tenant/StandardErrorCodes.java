package graal.systems.tenant;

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
    TENANT_CONFIGURATION_ERROR("TENANT_CONFIGURATION_ERROR", "Tenant is misconfigured"),
    ILLEGAL_OPERATION("ILLEGAL_OPERATION", "Illegal operation. %s"),
    /** Workstream 11: Keycloak provisioning failed and is surfaced (KeycloakTenantIdentityAdapter#createTenant). */
    IDENTITY_PROVISIONING_FAILED("IDENTITY_PROVISIONING_FAILED", "Realm %s could not be provisioned on the identity provider: %s"),
    /** 409: the identifier is, or was, the one of an organization (an identifier is given once). */
    TENANT_ID_ALREADY_USED("TENANT_ID_ALREADY_USED", "Identifier '%s' cannot be given: %s"),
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

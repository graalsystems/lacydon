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
    /** Chantier 11 : le provisionnement Keycloak a echoue et n'est plus avale (KeycloakTenantIdentityAdapter#createTenant). */
    IDENTITY_PROVISIONING_FAILED("IDENTITY_PROVISIONING_FAILED", "Realm %s could not be provisioned on the identity provider: %s"),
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

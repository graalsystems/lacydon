package graal.systems.iam.api;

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

import org.springframework.http.MediaType;

public interface Constants {

    String API = "/api";
    String V1 = API + "/v1";
    MediaType DATA_PATCH = MediaType.parseMediaType("application/json-patch+json;charset=UTF-8");

    MediaType DATA_ERROR = MediaType.parseMediaType("application/vnd.graal.systems.v1.error+json;charset=UTF-8");
    MediaType DATA_IDENTITY = MediaType.parseMediaType("application/vnd.graal.systems.v1.identity+json;charset=UTF-8");

    MediaType DATA_IDENTITY_PROVIDER = MediaType.parseMediaType("application/vnd.graal.systems.v1.identity-provider+json;charset=UTF-8");
    MediaType DATA_APPLICATION = MediaType.parseMediaType("application/vnd.graal.systems.v1.application+json;charset=UTF-8");
    MediaType DATA_GROUP = MediaType.parseMediaType("application/vnd.graal.systems.v1.group+json;charset=UTF-8");
    MediaType DATA_USER = MediaType.parseMediaType("application/vnd.graal.systems.v1.user+json;charset=UTF-8");
    MediaType DATA_ROLE = MediaType.parseMediaType("application/vnd.graal.systems.v1.role+json;charset=UTF-8");
    MediaType DATA_ROLE_ASSIGNMENT = MediaType.parseMediaType("application/vnd.graal.systems.v1.assignment+json;charset=UTF-8");
    MediaType DATA_ROLE_AND_ASSIGNMENT = MediaType.parseMediaType("application/vnd.graal.systems.v1.roleassignment+json;charset=UTF-8");
    MediaType DATA_ROLE_AND_PRINCIPAL_AND_ASSIGNMENT = MediaType.parseMediaType("application/vnd.graal.systems.v1.roleprincipalassignment+json;charset=UTF-8");
    MediaType DATA_AUDITLOG = MediaType.parseMediaType("application/vnd.graal.systems.v1.auditlog+json;charset=UTF-8");
    MediaType DATA_MFA_POLICY = MediaType.parseMediaType("application/vnd.graal.systems.v1.mfa-policy+json;charset=UTF-8");
    MediaType DATA_AUDIT_ACTION = MediaType.parseMediaType("application/vnd.graal.systems.v1.auditaction+json;charset=UTF-8");
}

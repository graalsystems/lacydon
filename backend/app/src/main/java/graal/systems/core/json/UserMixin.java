package graal.systems.core.json;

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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

public abstract class UserMixin {

    // Debt 15 (2026-10-03): `remoteUserId` (camelCase) was serialized, outside the contract. Declared in the
    // contract
    // as `remote_user_id`, omitted when unknown (NON_EMPTY, ADR 0014). A PATCH does not change
    // it (JsonUtils.DESIGNATION).
    @JsonProperty("remote_user_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String remoteUserId;
    // Accepted on INPUT (creating a user, passed to Keycloak), never serialized.
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String password;

    @JsonIgnore
    abstract boolean isNew();

}

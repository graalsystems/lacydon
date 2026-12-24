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

import java.time.Instant;


public abstract class RoleAssignmentMixin {

    @JsonProperty("resource_id")
    private String resourceId;

    @JsonProperty("resource_type")
    private String resourceType;

    @JsonProperty("principal_type")
    private String principalType;

    @JsonProperty("principal_id")
    private String principalId;

    @JsonProperty("role_id")
    private String roleId;

    @JsonProperty("expires_at")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Instant expiresAt;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean expired;

    @JsonIgnore
    abstract boolean isNew();

}

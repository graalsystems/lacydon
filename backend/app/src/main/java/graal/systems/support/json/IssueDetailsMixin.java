package graal.systems.support.json;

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

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;

@JsonTypeName("issue")
public abstract class IssueDetailsMixin {
    @JsonProperty("resource_type")
    private String resourceType;
    @JsonProperty("resource_id")
    private String resourceId;
}

package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;

/** {@code Session} in the contract (legacy schema in snake_case); the additions are {@code NON_EMPTY}. */
public abstract class SessionMixin {
    @JsonProperty("tenant_id")
    private String tenantId;
    @JsonProperty("workspace_id")
    private String workspaceId;
    @JsonProperty("project_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String projectId;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String name;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String kernel;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String owner;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String status;
    @JsonProperty("notebook_id")
    private String notebookId;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Instant created;
    @JsonProperty("last_time_used")
    private Instant lastTimeUsed;
}

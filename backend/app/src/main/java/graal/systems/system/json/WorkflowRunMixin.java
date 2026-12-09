package graal.systems.system.json;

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
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonView;
import graal.systems.core.Metadata;
import graal.systems.core.Views;

import java.time.Instant;

public abstract class WorkflowRunMixin {

    @JsonView(Views.Public.class)
    private String id;
    @JsonView(Views.Public.class)
    private String name;
    @JsonView(Views.Public.class)
    private String description;
    @JsonView(Views.Public.class)
    private String status;
    @JsonView(Views.Public.class)
    private Instant created;
    @JsonView(Views.Public.class)
    private Instant updated;
    @JsonView(Views.Internal.class)
    private Metadata metadata;
    @JsonView(Views.Public.class)
    @JsonProperty("job_id")
    private String jobId;
    @JsonView(Views.Public.class)
    @JsonProperty("project_id")
    private String projectId;
    @JsonView(Views.Public.class)
    @JsonProperty("infrastructure_id")
    private String infrastructureId;
    @JsonView(Views.Public.class)
    @JsonProperty("device_id")
    private String deviceId;

    @JsonView(Views.Public.class)
    @JsonProperty("workflow_id")
    private String workflowId;

    @JsonIgnore
    abstract boolean isNew();
}

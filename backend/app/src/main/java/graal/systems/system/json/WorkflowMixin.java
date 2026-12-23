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
import graal.systems.system.Options;
import graal.systems.system.Schedule;
import graal.systems.system.Sla;
import graal.systems.core.Metadata;
import graal.systems.core.Views;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public abstract class WorkflowMixin {

    @JsonView(Views.Public.class)
    private String id;
    @JsonView(Views.Public.class)
    private String name;
    @JsonView(Views.Public.class)
    private String description;
    @JsonView(Views.Public.class)
    @JsonProperty("project_id")
    private String projectId;
    @JsonView(Views.Public.class)
    @JsonProperty("identity_id")
    private String identityId;
    @JsonView(Views.Public.class)
    private Instant created;
    @JsonView(Views.Public.class)
    private Instant updated;
    @JsonView(Views.Public.class)
    private Schedule schedule;
    @JsonView(Views.Internal.class)
    private Metadata metadata;
    @JsonView(Views.Public.class)
    private Sla sla;
    @JsonView(Views.Public.class)
    private Map<String, String> labels = new HashMap<>();
    // Lot L2 (2026-10-21): absent from the JSON as long as it is not set (ADR 0014).
    @JsonProperty("max_active_runs")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Integer maxActiveRuns;
    // ADR 0102 (2026-11-03): absent from the JSON as long as they are not set (ADR 0014).
    @JsonView(Views.Public.class)
    @JsonProperty("failure_policy")
    private String failurePolicy;

    @JsonProperty("max_parallel_tasks")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private Integer maxParallelTasks;
    @JsonView(Views.Public.class)
    @JsonProperty("inputs")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private List<graal.systems.system.WorkflowInput> inputs;

    @JsonIgnore
    abstract boolean isNew();

}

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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
public abstract class TaskMixin {

    // Additions du 2026-10-10 (reprise par étape, F3.9) : NON_EMPTY, absentes du JSON tant qu'on ne les pose pas (ADR 0014).
    @JsonProperty("retries")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Integer retries;

    @JsonProperty("retry_delay_seconds")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Integer retryDelaySeconds;

    // Additions du 2026-10-21 (lot L2) : absentes du JSON tant qu'on ne les pose pas (ADR 0014).
    @JsonProperty("timeout_seconds")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Integer timeoutSeconds;

    @JsonProperty("trigger_rule")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String triggerRule;

    // ADR 0102 (2026-11-03) : absents du JSON tant qu'on ne les pose pas (ADR 0014).
    @JsonProperty("description")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String description;

    @JsonProperty("for_each")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String forEach;

    @JsonProperty("max_parallel")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Integer maxParallel;

    @JsonProperty("lock")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String lock;

    @JsonProperty("infrastructure_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String infrastructureId;

    @JsonProperty("device_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String deviceId;

    @JsonProperty("position")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private graal.systems.system.TaskPosition position;
}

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
import com.fasterxml.jackson.annotation.JsonTypeName;

import java.time.Instant;

@JsonTypeName("time")
public abstract class TimeTaskMixin {

    // Additions of 2026-10-19: NON_EMPTY, absent from the JSON as long as they are not set (ADR 0014).
    @JsonProperty("duration_seconds")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Integer durationSeconds;

    @JsonProperty("until")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Instant until;
}

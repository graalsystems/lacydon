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

@JsonTypeName("condition")
public abstract class ConditionTaskMixin {

    // Addition of 2026-10-19: NON_EMPTY, absent from the JSON as long as it is not set (ADR 0014).
    @JsonProperty("expression")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String expression;
}

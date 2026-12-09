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

@JsonTypeName("job")
public abstract class JobTaskMixin {

    // 2026-11-05 : absent du JSON tant qu'on ne le pose pas (ADR 0014).
    @JsonProperty("success_condition")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String successCondition;
}

// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.json;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;

/** JSON form of the step type (ADR 0102) : snake_case names, absent when empty (ADR 0014). */
@JsonTypeName("script")
public abstract class ScriptTaskMixin {

    @JsonProperty("parameters")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private java.util.List<String> parameters;

    // 2026-11-05 : absent du JSON tant qu'on ne le pose pas (ADR 0014).
    @JsonProperty("success_condition")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String successCondition;
}

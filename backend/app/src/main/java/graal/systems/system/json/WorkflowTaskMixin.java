// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.json;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;

@JsonTypeName("workflow")
public abstract class WorkflowTaskMixin {

    // ADR 0102 (2026-11-03): absent from the JSON as long as it is not set (ADR 0014).
    @JsonProperty("parameters")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private java.util.List<String> parameters;
}

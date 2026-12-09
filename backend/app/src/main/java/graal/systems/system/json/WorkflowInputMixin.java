// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.json;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** JSON form of the step type (ADR 0102) : snake_case names, absent when empty (ADR 0014). */
public abstract class WorkflowInputMixin {

    @JsonProperty("name")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String name;

    @JsonProperty("type")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String type;

    @JsonProperty("default")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String defaultValue;

    @JsonProperty("required")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Boolean required;

    @JsonProperty("description")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String description;

    @JsonProperty("enum")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private java.util.List<String> allowed;
}

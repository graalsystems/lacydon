// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.json;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;

/** JSON form of the step type (ADR 0102) : snake_case names, absent when empty (ADR 0014). */
@JsonTypeName("inference")
public abstract class InferenceTaskMixin {

    @JsonProperty("provider")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String provider;

    @JsonProperty("endpoint_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String endpointId;

    @JsonProperty("connection_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String connectionId;

    @JsonProperty("model")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String model;

    @JsonProperty("operation")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String operation;

    @JsonProperty("prompt")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String prompt;

    @JsonProperty("input")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String input;
}

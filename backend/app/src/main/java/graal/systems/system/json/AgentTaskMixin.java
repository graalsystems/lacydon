// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.json;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;

/** JSON form of the step type (ADR 0102) : snake_case names, absent when empty (ADR 0014). */
@JsonTypeName("agent")
public abstract class AgentTaskMixin {

    @JsonProperty("provider")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String provider;

    @JsonProperty("prompt")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String prompt;

    @JsonProperty("system")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String system;

    @JsonProperty("model")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String model;

    @JsonProperty("rag_index_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String ragIndexId;

    @JsonProperty("output_format")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String outputFormat;

    @JsonProperty("temperature")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Double temperature;

    @JsonProperty("max_tokens")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Integer maxTokens;

    @JsonProperty("connection_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String connectionId;

    @JsonProperty("path")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String path;

    @JsonProperty("poll_interval_seconds")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Integer pollIntervalSeconds;
}

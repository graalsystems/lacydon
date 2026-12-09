// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.json;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;

/** JSON form of the step type (ADR 0102) : snake_case names, absent when empty (ADR 0014). */
@JsonTypeName("catalog")
public abstract class CatalogTaskMixin {

    @JsonProperty("provider")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String provider;

    @JsonProperty("connection_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String connectionId;

    @JsonProperty("action")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String action;

    @JsonProperty("pipeline")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String pipeline;

    @JsonProperty("wait")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Boolean wait;

    @JsonProperty("entity")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String entity;

    @JsonProperty("entity_type")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String entityType;

    @JsonProperty("upstream")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private java.util.List<String> upstream;

    @JsonProperty("max_failures")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Integer maxFailures;

    @JsonProperty("poll_interval_seconds")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Integer pollIntervalSeconds;
}

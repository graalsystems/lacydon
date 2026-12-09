// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.json;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;

/** JSON form of the step type (ADR 0102) : snake_case names, absent when empty (ADR 0014). */
@JsonTypeName("wait")
public abstract class WaitTaskMixin {

    @JsonProperty("sensor")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String sensor;

    @JsonProperty("connection_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String connectionId;

    @JsonProperty("url")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String url;

    @JsonProperty("path")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String path;

    @JsonProperty("condition")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String condition;

    @JsonProperty("bucket_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String bucketId;

    @JsonProperty("prefix")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String prefix;

    @JsonProperty("min_count")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Integer minCount;

    @JsonProperty("job_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String jobId;

    @JsonProperty("workflow_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String workflowId;

    @JsonProperty("since")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String since;

    @JsonProperty("poke_interval_seconds")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Integer pokeIntervalSeconds;

    @JsonProperty("soft_fail")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Boolean softFail;
}

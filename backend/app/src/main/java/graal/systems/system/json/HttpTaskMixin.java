// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.json;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;

/** JSON form of the step type (ADR 0102) : snake_case names, absent when empty (ADR 0014). */
@JsonTypeName("http")
public abstract class HttpTaskMixin {

    @JsonProperty("connection_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String connectionId;

    @JsonProperty("url")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String url;

    @JsonProperty("method")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String method;

    @JsonProperty("path")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String path;

    @JsonProperty("query")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private java.util.Map<String, String> query;

    @JsonProperty("headers")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private java.util.Map<String, String> headers;

    @JsonProperty("body")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String body;

    @JsonProperty("content_type")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String contentType;

    @JsonProperty("expected_status")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private java.util.List<Integer> expectedStatus;

    @JsonProperty("success_condition")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String successCondition;
}

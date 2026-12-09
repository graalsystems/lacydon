// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.json;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;

/** JSON form of the step type (ADR 0102) : snake_case names, absent when empty (ADR 0014). */
@JsonTypeName("approval")
public abstract class ApprovalTaskMixin {

    @JsonProperty("message")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String message;

    @JsonProperty("approvers")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private java.util.List<String> approvers;

    @JsonProperty("on_timeout")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String onTimeout;

    @JsonProperty("forbid_self_approval")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Boolean forbidSelfApproval;
}

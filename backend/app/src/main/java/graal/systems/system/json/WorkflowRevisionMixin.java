// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.json;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** JSON form of a workflow revision (ADR 0102 §6). */
public abstract class WorkflowRevisionMixin {

    @JsonProperty("workflow_id")
    private String workflowId;

    @JsonProperty("tasks_count")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer tasksCount;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private graal.systems.system.Workflow definition;
}

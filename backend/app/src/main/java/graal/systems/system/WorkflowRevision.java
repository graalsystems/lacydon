// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import lombok.Data;

import java.time.Instant;

/** A saved definition of a workflow (ADR 0102 §6). */
@Data
public class WorkflowRevision {
    private String workflowId;
    private int revision;
    private Instant created;
    private String author;
    private String name;
    private Integer tasksCount;
    /** The definition ; absent from a listing. */
    private Workflow definition;
}

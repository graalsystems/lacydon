// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import lombok.Data;

/** The decision on an approval step (ADR 0102). */
@Data
public class WorkflowStepDecision {
    private Boolean approved;
    private String comment;
}

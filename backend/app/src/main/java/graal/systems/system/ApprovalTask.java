// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import lombok.Data;

import java.util.List;

/** A human approval (ADR 0102). */
@Data
public class ApprovalTask extends Task {
    private String message;
    private List<String> approvers;
    private String onTimeout;
    /** Quatre yeux : le lanceur du run ne décide pas. */
    private Boolean forbidSelfApproval;
}

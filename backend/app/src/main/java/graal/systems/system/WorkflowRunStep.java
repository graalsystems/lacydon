// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import java.time.Instant;

/**
 * One ATTEMPT of a step of a workflow run (2026-10-10, registry F3.7/F3.9): the row of
 * {@code s_system.workflow_run_step}. The execution state of a workflow lives in the database, no longer in
 * the memory of a replica: a restart of graal-api resumes where it was.
 *
 * <p>Statuses: {@value #STARTING} (the attempt is reserved, its job run not yet recorded),
 * {@value #RUNNING} (a job run exists, {@code jobRunId}), then {@value #SUCCEEDED} or
 * {@value #FAILED}. A milestone (start, end) is written directly as {@value #SUCCEEDED}.
 *
 * @param attempt the attempt, starting at 1; a retry ({@code Task#retries}) creates a new one
 */
public record WorkflowRunStep(String workflowRunId, String tenantId, String taskName, int attempt,
                              String jobId, String jobRunId, String status, String error,
                              Instant created, Instant updated,
                              java.util.Map<String, Object> outputs, String progress,
                              java.util.Map<String, Object> state, Instant nextPollAt, Instant leaseUntil,
                              String lockName) {

    /** A step attempt as before ADR 0102 (no outputs, no external state). */
    public WorkflowRunStep(String workflowRunId, String tenantId, String taskName, int attempt,
                           String jobId, String jobRunId, String status, String error,
                           Instant created, Instant updated) {
        this(workflowRunId, tenantId, taskName, attempt, jobId, jobRunId, status, error, created, updated,
                null, null, null, null, null, null);
    }

    /** The same attempt with another status, error and outputs. */
    public WorkflowRunStep finished(String status, String error, java.util.Map<String, Object> outputs, Instant now) {
        return new WorkflowRunStep(this.workflowRunId, this.tenantId, this.taskName, this.attempt, this.jobId,
                this.jobRunId, status, error, this.created, now, outputs == null ? this.outputs : outputs, this.progress,
                this.state, this.nextPollAt, null, this.lockName);
    }

    /** The parent step of an item row {@code name[i]} of a {@code for_each}, or the name itself. */
    public static String baseName(String taskName) {
        int bracket = taskName == null ? -1 : taskName.lastIndexOf('[');
        if (bracket > 0 && taskName.endsWith("]")) {
            String index = taskName.substring(bracket + 1, taskName.length() - 1);
            if (!index.isEmpty() && index.chars().allMatch(Character::isDigit)) {
                return taskName.substring(0, bracket);
            }
        }
        return taskName;
    }

    /** The item index of a row {@code name[i]}, or -1 for a step row. */
    public static int itemIndex(String taskName) {
        String base = baseName(taskName);
        if (base.equals(taskName)) {
            return -1;
        }
        return Integer.parseInt(taskName.substring(base.length() + 1, taskName.length() - 1));
    }

    /** {@code name[i]}. */
    public static String itemName(String taskName, int index) {
        return taskName + "[" + index + "]";
    }

    public static final String STARTING = "starting";
    public static final String RUNNING = "running";
    public static final String SUCCEEDED = "succeeded";
    public static final String FAILED = "failed";
    /**
     * SKIPPED step (2026-10-19): a false {@code ConditionTask}, or a step downstream of it. It
     * counts as finished for the end of the run, never as a failure.
     */
    public static final String SKIPPED = "skipped";

    public boolean isFinished() {
        return SUCCEEDED.equals(this.status) || FAILED.equals(this.status) || SKIPPED.equals(this.status);
    }
}

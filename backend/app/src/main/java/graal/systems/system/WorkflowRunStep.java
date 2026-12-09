// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import java.time.Instant;

/**
 * Une TENTATIVE d'étape d'un run de workflow (2026-10-10, registre F3.7/F3.9) : la ligne de
 * {@code s_system.workflow_run_step}. L'état d'exécution d'un workflow vit en base, plus dans la
 * mémoire d'une réplique : un redémarrage de graal-api reprend là où il en était.
 *
 * <p>Statuts : {@value #STARTING} (la tentative est réservée, son run de job pas encore noté),
 * {@value #RUNNING} (un run de job existe, {@code jobRunId}), puis {@value #SUCCEEDED} ou
 * {@value #FAILED}. Un jalon (début, fin) s'écrit directement {@value #SUCCEEDED}.
 *
 * @param attempt la tentative, à partir de 1 ; une reprise ({@code Task#retries}) en crée une nouvelle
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
     * Étape SAUTÉE (2026-10-19) : une {@code ConditionTask} fausse, ou une étape en aval d'elle. Elle
     * compte comme terminée pour la fin du run, jamais comme un échec.
     */
    public static final String SKIPPED = "skipped";

    public boolean isFinished() {
        return SUCCEEDED.equals(this.status) || FAILED.equals(this.status) || SKIPPED.equals(this.status);
    }
}

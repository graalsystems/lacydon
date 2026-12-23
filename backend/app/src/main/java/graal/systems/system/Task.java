package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Getter;
import lombok.Setter;

import java.io.Serializable;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Getter
@Setter
public abstract class Task implements Serializable {
    private String name;
    private List<String> depends;
    /**
     * Step retry (2026-10-10, registry F3.9): number of NEW attempts after a failure
     * (0 or absent = none). Each attempt is a new run of the job, which receives its number in
     * {@code GRAAL_ATTEMPT}. Capped by {@code WorkflowDag#MAX_RETRIES}.
     */
    private Integer retries;
    /** Delay before a new attempt, in seconds (absent = {@code WorkflowDag#DEFAULT_RETRY_DELAY_SECONDS}). */
    private Integer retryDelaySeconds;
    /**
     * Maximum duration of ONE attempt of the step, in seconds (2026-10-21, lot L2; 1 to
     * {@code WorkflowDag#MAX_TIMEOUT_SECONDS}, absent = no timeout other than that of the job and the run).
     * When exceeded, the
     * step's run is killed and the attempt is marked failed (retry included). Only applies to
     * steps that launch a run (job, script, sub-workflow).
     */
    private Integer timeoutSeconds;
    /**
     * Trigger rule (2026-10-21, lot L2): {@code all_success} (default: all dependencies have
     * succeeded or were skipped), {@code all_done} (all dependencies are finished, whatever
     * their fate: repair, clean up, reapply permissions) or {@code one_failed} (at least one dependency has
     * failed: compensation). See {@code WorkflowDag.TriggerRule}.
     */
    private String triggerRule;
    /** What the step does (ADR 0102, shown by the console). */
    private String description;
    /** Fan-out (ADR 0102) : a template rendering a JSON array, or a JSON array literal. */
    private String forEach;
    /** With {@link #forEach} : items in flight at the same time (default {@code WorkflowDag#DEFAULT_MAX_PARALLEL}). */
    private Integer maxParallel;
    /** A named lock of the project (ADR 0102) : two steps holding it never run at the same time. */
    private String lock;
    /** Job, script : the infrastructure of this step instead of the run's (ADR 0102). */
    private String infrastructureId;
    /** Job, script : the device of this step instead of the run's. */
    private String deviceId;
    /** Where the console draws the step (no effect on the execution). */
    private TaskPosition position;
}

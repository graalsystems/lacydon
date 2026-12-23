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

import graal.systems.core.Metadata;
import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;

import java.io.Serializable;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Data
public class Workflow implements Serializable, Persistable<String> {
    /**
     * A incremental unique identifier.
     */
    @Id
    private String id;

    private String projectId;
    /**
     * The workflow name.
     */
    private String name;
    /**
     * A description.
     */
    private String description;

    private String owner;

    private String identityId;
    /**
     * Represent the instant of the creation of this workflow.
     */
    private Instant created;
    /**
     * Represent the instant when the workflow has been updated.
     */
    private Instant updated;

    private Schedule schedule = new RunOnceSchedule();
    /**
     * A raw bucket containing all the specific properties of the workflow.
     */
    private Metadata metadata;

    private Map<String, String> parameters = new HashMap<>();

    private List<Task> tasks;

    private Map<String, String> labels = new HashMap<>();

    private Notifications notifications;

    /** Service commitment (lot L5): optional. */
    private Sla sla;
    /**
     * Maximum number of runs IN PROGRESS at once (2026-10-21, lot L2); absent = unlimited (the previous
     * behavior). Beyond it, a manual launch is refused (409 {@code workflow_concurrency}) and a scheduled
     * occurrence is skipped and logged. At least 1.
     */
    private Integer maxActiveRuns;
    /** Steps in flight at the same time in ONE run (ADR 0102) ; absent = unlimited. */
    private Integer maxParallelTasks;
    /**
     * What a definitive failure does to the rest of the run (2026-12-11): {@link #FAILURE_POLICY_STOP} (default,
     * the previous behavior) — no {@code all_success} step starts anymore, wherever it is;
     * {@link #FAILURE_POLICY_DOWNSTREAM} — only the {@code all_success} steps DOWNSTREAM of the failure are
     * skipped, independent branches continue. The run ends in failure in both cases.
     */
    private String failurePolicy;

    public static final String FAILURE_POLICY_STOP = "stop";
    public static final String FAILURE_POLICY_DOWNSTREAM = "downstream";
    /** The declared parameters (ADR 0102). */
    private List<WorkflowInput> inputs;

    @Transient
    public boolean isNew() {
        return true;
    }

}

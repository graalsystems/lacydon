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

    /** Engagement de service (lot L5) : facultatif. */
    private Sla sla;
    /**
     * Nombre maximal de runs EN COURS à la fois (2026-10-21, lot L2) ; absent = illimité (le comportement
     * d'avant). Au-delà, un lancement manuel est refusé (409 {@code workflow_concurrency}) et une échéance
     * du planificateur est sautée et journalisée. Au moins 1.
     */
    private Integer maxActiveRuns;
    /** Steps in flight at the same time in ONE run (ADR 0102) ; absent = unlimited. */
    private Integer maxParallelTasks;
    /** The declared parameters (ADR 0102). */
    private List<WorkflowInput> inputs;

    @Transient
    public boolean isNew() {
        return true;
    }

}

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

import lombok.Data;

@Data
public class JobTask extends Task {
    private String ref;

    /**
     * Step-specific parameters (2026-10-21, lot L2), {@code name=value}. They add to those of the workflow
     * run, which win for a common name (the launch takes precedence over the step default); the engine
     * passes them to the job run in {@code GRAAL_WORKFLOW_PARAMETERS} (JSON).
     */
    private java.util.List<String> parameters;

    /**
     * Success condition of the step (2026-11-05): a {@link graal.systems.system.domain.WorkflowCondition} expression
     * on the results of the run of the step ITSELF ({@code results.<key>}, alias {@code outputs}), evaluated when
     * that run
     * ends {@code complete}. False, or a result read is absent: the attempt fails (the job run stays
     * {@code complete}) and the retries apply.
     */
    private String successCondition;
}

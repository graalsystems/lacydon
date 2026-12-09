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
public class WorkflowTask extends Task {
    private String ref;
    /** Parameters given to the sub-workflow run, {@code name=value} ; values are templates (ADR 0102). */
    private java.util.List<String> parameters;
}

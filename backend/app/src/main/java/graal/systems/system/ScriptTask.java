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
public class ScriptTask extends Task {
    private String script;
    /** Parameters of the step, {@code name=value} ; values are templates (ADR 0102). */
    private java.util.List<String> parameters;
    /** Success condition on the results of the step's run (2026-11-05), like {@link JobTask#getSuccessCondition()}. */
    private String successCondition;
}

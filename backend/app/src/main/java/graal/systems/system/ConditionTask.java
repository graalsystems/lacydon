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

/**
 * A branch (2026-10-19): its {@code expression} is evaluated by graal-api on the statuses and
 * results of the UPSTREAM steps ({@code graal.systems.system.domain.WorkflowCondition}, closed grammar,
 * no code executed). True: the step succeeds and its dependents start. False: the step is
 * {@code skipped}, and so is every step that depends on it.
 */
@Data
public class ConditionTask extends Task {
    private String expression;
}

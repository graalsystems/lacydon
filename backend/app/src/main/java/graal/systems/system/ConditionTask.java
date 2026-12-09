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
 * Un branchement (2026-10-19) : son {@code expression} est évaluée par graal-api sur les statuts et les
 * résultats des étapes AMONT ({@code graal.systems.system.domain.WorkflowCondition}, grammaire fermée,
 * aucun code exécuté). Vraie : l'étape réussit et ses dépendantes partent. Fausse : l'étape est
 * {@code skipped}, et toute étape qui en dépend aussi.
 */
@Data
public class ConditionTask extends Task {
    private String expression;
}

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
     * Paramètres propres à l'étape (2026-10-21, lot L2), {@code nom=valeur}. Ils s'ajoutent à ceux du run de
     * workflow, qui l'emportent en cas de nom commun (le lancement prime sur le défaut de l'étape) ; le moteur
     * les passe au run de job dans {@code GRAAL_WORKFLOW_PARAMETERS} (JSON).
     */
    private java.util.List<String> parameters;

    /**
     * Condition de réussite de l'étape (2026-11-05) : une expression {@link graal.systems.system.domain.WorkflowCondition}
     * sur les résultats du run de l'étape ELLE-MÊME ({@code results.<clé>}, alias {@code outputs}), évaluée quand ce run
     * finit {@code complete}. Fausse, ou un résultat lu absent : la tentative échoue (le run de job, lui, reste
     * {@code complete}) et les reprises s'appliquent.
     */
    private String successCondition;
}

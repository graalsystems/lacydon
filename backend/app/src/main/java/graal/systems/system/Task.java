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
     * Reprise de l'étape (2026-10-10, registre F3.9) : nombre de NOUVELLES tentatives après un échec
     * (0 ou absent = aucune). Chaque tentative est un nouveau run du job, qui reçoit son numéro dans
     * {@code GRAAL_ATTEMPT}. Plafonné par {@code WorkflowDag#MAX_RETRIES}.
     */
    private Integer retries;
    /** Délai avant une nouvelle tentative, en secondes (absent = {@code WorkflowDag#DEFAULT_RETRY_DELAY_SECONDS}). */
    private Integer retryDelaySeconds;
    /**
     * Délai maximal d'UNE tentative de l'étape, en secondes (2026-10-21, lot L2 ; 1 à
     * {@code WorkflowDag#MAX_TIMEOUT_SECONDS}, absent = aucun autre délai que celui du job et du run). Dépassé, le
     * run de l'étape est tué et la tentative est marquée en échec (reprise comprise). Ne vaut que pour les
     * étapes qui lancent un run (job, script, sous-workflow).
     */
    private Integer timeoutSeconds;
    /**
     * Règle de déclenchement (2026-10-21, lot L2) : {@code all_success} (défaut : toutes les dépendances ont
     * réussi ou ont été sautées), {@code all_done} (toutes les dépendances sont terminées, quel que soit
     * leur sort : réparer, nettoyer, réappliquer des droits) ou {@code one_failed} (au moins une dépendance a
     * échoué : compensation). Voir {@code WorkflowDag.TriggerRule}.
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

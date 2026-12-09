package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import java.time.Instant;

/**
 * Une SESSION interactive (ADR 0042 §5) : un noyau Jupyter vivant, porté par un espace de travail de
 * type {@code kernel} (Deployment, Service et NetworkPolicy de l'ADR 0028), dont graal-api relaie
 * l'exécution des cellules ({@code POST /sessions/{id}}). Remplace les sessions « live coding » du
 * moteur low-code sur un Zeppelin permanent (legacy), retirées avec lui.
 */
@Data
public class Session {
    private String id;
    private String tenantId;
    /** L'espace de travail {@code kernel} qui porte le noyau : ses droits sont ceux de la session. */
    private String workspaceId;
    private String projectId;
    private String name;
    /** Le noyau ({@code python3}). */
    private String kernel;
    private String owner;
    /** L'état de l'espace : {@code starting}, {@code running}, {@code stopped}… (lu à la demande). */
    private String status;
    /** Au contrat legacy : l'adresse interne du noyau n'est JAMAIS rendue (vide). */
    private String address = "";
    /** Au contrat legacy (Zeppelin) : sans objet, vide. */
    private String notebookId = "";
    private Instant created;
    private Instant lastTimeUsed;
}

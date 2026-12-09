package graal.systems.system.adapter;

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

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

/**
 * Lectures et état du suivi de service (lot L5, 2026-10-21) : fenêtre de runs d'un job ou d'un workflow,
 * cibles ayant un engagement, alertes ouvertes (dé-duplication) et dernier succès par job (gauge).
 */
public interface SlaRepositoryAdapter {

    enum Kind {
        JOB("run", "job_id", "job"),
        WORKFLOW("workflow_run", "workflow_id", "workflow");

        public final String runTable;
        public final String idColumn;
        public final String targetTable;

        Kind(String runTable, String idColumn, String targetTable) {
            this.runTable = runTable;
            this.idColumn = idColumn;
            this.targetTable = targetTable;
        }
    }

    /**
     * Ce que le suivi lit d'une cible : les runs terminés de la fenêtre, le dernier succès (toutes dates),
     * le résultat du dernier run terminé et le début du plus ancien run encore actif.
     */
    record Window(List<graal.systems.system.FinishedRun> finished, Instant lastSuccessAt, Boolean lastFinishedFailed, Instant activeSince) {
    }

    record Target(String tenantId, Kind kind, String id) {
    }

    /** Une alerte ouverte : {@code type} vaut {@code late}, {@code slow} ou {@code failed}. */
    record OpenAlert(String type, Instant openedAt) {
    }

    /** Le dernier succès d'un job, pour la série {@code graal_run_last_success_timestamp_seconds}. */
    record LastSuccess(String tenantId, String projectId, String jobId, Instant at) {
    }

    Mono<Window> window(String tenantId, Kind kind, String targetId, Instant since);

    /** Les jobs et workflows de tous les locataires qui déclarent un engagement de service. */
    Flux<Target> findTargetsWithSla();

    Flux<OpenAlert> findOpenAlerts(String tenantId, Kind kind, String targetId);

    /** Vrai si l'alerte vient d'être ouverte (première insertion) : seule cette réplique la notifie. */
    Mono<Boolean> openAlert(String tenantId, Kind kind, String targetId, String type, Instant now);

    /** Vrai si l'alerte était ouverte et vient d'être fermée. */
    Mono<Boolean> closeAlert(String tenantId, Kind kind, String targetId, String type);

    /** Au plus {@code limit} jobs ayant déjà réussi, les plus récemment réussis d'abord. */
    Flux<LastSuccess> findLastSuccessByJob(int limit);
}

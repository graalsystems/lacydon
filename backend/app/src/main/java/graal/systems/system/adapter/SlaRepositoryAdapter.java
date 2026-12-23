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
 * Reads and state of service tracking (lot L5, 2026-10-21): window of runs of a job or a workflow,
 * targets with a commitment, open alerts (de-duplication) and last success per job (gauge).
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
     * What tracking reads of a target: the finished runs of the window, the last success (all dates),
     * the result of the last finished run and the start of the oldest run still active.
     */
    record Window(List<graal.systems.system.FinishedRun> finished, Instant lastSuccessAt, Boolean lastFinishedFailed, Instant activeSince) {
    }

    record Target(String tenantId, Kind kind, String id) {
    }

    /** An open alert: {@code type} is {@code late}, {@code slow} or {@code failed}. */
    record OpenAlert(String type, Instant openedAt) {
    }

    /** The last success of a job, for the {@code graal_run_last_success_timestamp_seconds} series. */
    record LastSuccess(String tenantId, String projectId, String jobId, Instant at) {
    }

    Mono<Window> window(String tenantId, Kind kind, String targetId, Instant since);

    /** The jobs and workflows of all tenants that declare a service level commitment. */
    Flux<Target> findTargetsWithSla();

    Flux<OpenAlert> findOpenAlerts(String tenantId, Kind kind, String targetId);

    /** True if the alert has just been opened (first insert): only this replica notifies it. */
    Mono<Boolean> openAlert(String tenantId, Kind kind, String targetId, String type, Instant now);

    /** True if the alert was open and has just been closed. */
    Mono<Boolean> closeAlert(String tenantId, Kind kind, String targetId, String type);

    /** At most {@code limit} jobs that have already succeeded, most recently successful first. */
    Flux<LastSuccess> findLastSuccessByJob(int limit);
}

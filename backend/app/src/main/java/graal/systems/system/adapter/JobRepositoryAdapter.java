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

import graal.systems.security.rbac.ReadableRows;
import graal.systems.system.*;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Collection;
import java.util.Optional;

public interface JobRepositoryAdapter {

    Mono<Job> createJob(Tenant tenant, Project project, Job job);

    Mono<Job> updateJob(Tenant tenant, Job job);

    Mono<Void> deleteJob(Tenant tenant, Job job);

    Flux<Job> findJobsWithUserScope(Tenant tenant, Optional<String> type);

    Mono<Page<Job>> findJobsWithUserScope(Tenant tenant, Optional<String> type, Pageable pageRequest, ReadableRows readable);

    Mono<Job> findJobByJobId(Tenant tenant, String jobId);

    /** The {@code user} jobs of a project with this name (lot L6, apply by name): zero, one, or several (ambiguous). */
    Flux<Job> findUserJobsByProjectAndName(Tenant tenant, String projectId, String name);

    /**
     * The {@code system} jobs of a project with this name (the connection test job, ADR 0071 addendum); empty by
     * default.
     */
    default Flux<Job> findSystemJobsByProjectAndName(Tenant tenant, String projectId, String name) {
        return Flux.empty();
    }

    Mono<JobRun> createRunForJob(Tenant tenant, Job job, JobRun jobRun);

    Mono<JobRun> updateRun(Tenant tenant, Job job, JobRun jobRun);

    /**
     * Like {@link #updateRun}, but zero rows written raises NothingWrittenException (RUN_NOT_FOUND): the API PATCH
     * (debt 29).
     */
    Mono<JobRun> updateExistingRun(Tenant tenant, Job job, JobRun jobRun);

    /**
     * Sets the status of a run for an event (ADR 0085, security review of 2026-10-19), in ONE conditional
     * statement: the row is only written if the run is not yet FINISHED and its status is not a terminal status
     * OTHER than the one being set. {@code finishing} (event {@code complete}, {@code failed}, {@code killed})
     * marks the run finished. Returns {@code true} if the row was written: only this winner triggers the effects
     * (results, usage, notifications, triggers), even with two replicas and even if a device replays its end.
     */
    Mono<Boolean> transitionRun(Tenant tenant, Job job, JobRun jobRun, boolean finishing);

    Flux<JobRun> findRunsByJobId(Tenant tenant, Job job);

    /**
     * Where the job's runs have run: the DISTINCT ({@code infrastructure_id}, {@code device_id}) pairs, returned
     * as {@link JobRun} reduced to these two fields (2026-11-25: the cleanup of a deleted job no longer reads
     * all its runs). By default, all the runs (test adapters).
     */
    default Flux<JobRun> findRunTargetsByJobId(Tenant tenant, Job job) {
        return findRunsByJobId(tenant, job);
    }

    /**
     * Where the PROJECT's runs have run (2026-11-25, cleanup of a deleted project): the DISTINCT ({@code
     * infrastructure_id}, {@code device_id}) pairs of {@code s_system.run}, bounded to the tenant and the
     * project, as {@link JobRun} reduced to these two fields. By default (test adapters): a run without a
     * target, that is, a sweep of all of them, bounded.
     */
    default Flux<JobRun> findRunTargetsByProject(Tenant tenant, graal.systems.system.Project project) {
        return Flux.just(new JobRun());
    }

    Mono<JobRun> findRunByJobIdAndRunId(Tenant tenant, String jobId, String runId);

    Mono<Void> deleteRunForJob(Tenant tenant, Job job, JobRun jobRun);

    default Flux<RunWithJob> findLatestRunsWithUserScope(Tenant tenant, Integer number, Optional<String> status) {
        return findLatestRunsWithUserScope(tenant, number, status, Optional.empty());
    }

    /** {@code externalRef}: only the runs launched with this external reference. */
    Flux<RunWithJob> findLatestRunsWithUserScope(Tenant tenant, Integer number, Optional<String> status, Optional<String> externalRef);

    Mono<RunStats> getStatsByJobId(Tenant tenant, String jobId);

    Mono<RunStats> getStatsByProject(Tenant tenant, Project project);

    Mono<Page<Job>> findJobsWithUserScopeByProject(Tenant tenant, Project project, Optional<String> type, Pageable pageRequest,
                                                   ReadableRows readable);

    Mono<Void> deleteRunForProject(Tenant tenant, Project project);

    Mono<Void> deleteJobForProject(Tenant tenant, Project project);

    /** The ids of the project's jobs: what is needed to remove their assignments before deleting them. */
    Flux<String> findJobIdsForProject(Tenant tenant, Project project);

    Mono<Void> deleteRunForJob(Tenant tenant, Job job);

    /**
     * The tenant's runs launched on an INFRASTRUCTURE (not on a device) whose status is in
     * {@code statuses}, each with its job — all scopes together (a workflow step run
     * consumes as much as any other). Basis of the run resource quotas (SEC-12).
     */
    /**
     * Serializes the run launches of ONE tenant until the end of the current transaction
     * (SEC-12): {@code pg_advisory_xact_lock}. Taken before counting the running runs, it covers the
     * quota check AND the write of the run: two simultaneous launches no longer both take
     * the last slot. Without an enclosing transaction, the lock is released immediately: the caller must
     * have one ({@code JobManager#createRunForJob} is {@code @Transactional}).
     */
    Mono<Void> lockRunLaunches(Tenant tenant);

    /**
     * The tenant's runs whose {@code owner} is the owner (the principal that launched them: a machine token only
     * launches under its own name, {@code JobManager#checkClientOwner}) created since {@code since}, each with
     * its job, most recent first. Basis of the compute guardrails of an agent policy (concurrent runs, spending
     * of the day).
     */
    Flux<RunWithJob> findRunsByOwnerSince(Tenant tenant, String owner, java.time.Instant since);

    /**
     * Security review of K2/K4 (2026-11-25, minor 1): the "only one connection test in flight" lock of
     * {@code key} (Kerberos identity or connection, {@code ConnectionTestRuns#lockKey}) in the tenant, WITHOUT waiting
     * ({@code pg_try_advisory_xact_lock}): true if it is taken, false if another transaction — another replica —
     * holds it. Held until the end of the current transaction, which must cover the check of the running runs
     * AND the write of the run ({@code ConnectionTestRunManager}). Outside PostgreSQL: true.
     */
    Mono<Boolean> tryLockConnectionTest(Tenant tenant, String key);

    Flux<RunWithJob> findRunsOnInfrastructuresByStatuses(Tenant tenant, Collection<String> statuses);

    default Flux<RunWithJob> findLatestRunsByProjectWithUserScope(Tenant tenant, Project project, Integer number, Optional<String> status) {
        return findLatestRunsByProjectWithUserScope(tenant, project, number, status, Optional.empty());
    }

    Flux<RunWithJob> findLatestRunsByProjectWithUserScope(Tenant tenant, Project project, Integer number, Optional<String> status, Optional<String> externalRef);
}

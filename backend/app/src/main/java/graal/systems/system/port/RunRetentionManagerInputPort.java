package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.JobRun;
import graal.systems.system.PagedLogs;
import graal.systems.system.RunReport;
import reactor.core.publisher.Mono;

import java.util.Collection;
import java.util.Map;

/**
 * What survives a run's pod (lots L3 and L4, ADR 0083 §4): the end of the log and the execution report,
 * stored in the database at the end of the run, served by the existing run routes, purged at 30 days.
 */
public interface RunRetentionManagerInputPort {

    /** Keys, in the end event metadata, of what {@code RunEventWatcher} re-read (removed before the event is stored). */
    String LOG = "retained_log";
    String REPORT = "retained_report";

    /** Stores what the run left ({@code log} or {@code report} may be {@code null}); platform only (end event). */
    Mono<Void> record(Tenant tenant, JobRun run, String log, Map<String, Object> report);

    /**
     * The end of the log that was kept, in the format of {@code GET .../logs}. Empty if there is none.
     * NO permission check here: the caller (the {@code getLogs} route) has already read the job and the run.
     */
    Mono<PagedLogs> findLogs(Tenant tenant, JobRun run);

    /** The execution report of the run (empty lists if the run declared none); same remark about the permission. */
    Mono<RunReport> findReport(Tenant tenant, JobRun run);

    /**
     * ADR 0111: stores the run's measures (set by the platform and declared by the run), at the KEPT end of the run.
     * Platform only (end event).
     */
    Mono<Void> recordMeasures(Tenant tenant, JobRun run, java.util.List<graal.systems.system.RunMeasure> measures, java.time.Instant at);

    /** The measures of a run (empty list if it has none); NO permission check here, the route has already read the job. */
    Mono<graal.systems.system.RunMeasure.OfRun> findRunMeasures(Tenant tenant, JobRun run);

    /** The series of a measure over a job: one point per run, 500 at most; same remark about the permission. */
    Mono<graal.systems.system.RunMeasure.Series> findMeasureSeries(Tenant tenant, String jobId, String name, java.time.Instant from, java.time.Instant to);

    /** The known measure names of a job; same remark about the permission. */
    Mono<graal.systems.system.RunMeasure.Names> findMeasureNames(Tenant tenant, String jobId);

    /** Forgets what the job's runs left (job deletion). Best effort: a failure is logged, the deletion continues. */
    Mono<Void> forgetJob(Tenant tenant, String jobId);

    /** Same for several jobs (project deletion). */
    Mono<Void> forgetJobs(Tenant tenant, Collection<String> jobIds);

    /** Forgets what ONE run left (run deletion). */
    Mono<Void> forgetRun(Tenant tenant, String runId);

    /** Forgets everything the tenant left (tenant deletion). */
    Mono<Void> forgetTenant(Tenant tenant);

    /** Purges what is older than the retention period; the number of rows deleted. */
    Mono<Long> purgeExpired();
}

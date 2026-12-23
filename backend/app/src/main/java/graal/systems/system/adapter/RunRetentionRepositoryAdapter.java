package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Collection;

/** The storage of what survives a run's pod (lots L3 and L4, ADR 0083 §4): end of the log, execution report. */
public interface RunRetentionRepositoryAdapter {

    /** Stores (or replaces) the end of the run log. */
    Mono<Void> saveLog(Tenant tenant, String jobId, String runId, String content, boolean truncated, Instant at);

    /** The retained end of the log, empty if there is none. */
    Mono<String> findLog(Tenant tenant, String runId);

    /** Stores (or replaces) the execution report (JSON) of the run. */
    Mono<Void> saveReport(Tenant tenant, String jobId, String runId, String document, Instant at);

    /** The retained report (JSON), empty if there is none. */
    Mono<String> findReport(Tenant tenant, String runId);

    /** ADR 0111: stores (or replaces, by name and dimensions) the measures of the run, all dated {@code at}. */
    Mono<Void> saveMeasures(Tenant tenant, String jobId, String runId, java.util.List<graal.systems.system.RunMeasure> measures, Instant at);

    /** The measures of a run, by name then dimensions. */
    reactor.core.publisher.Flux<graal.systems.system.RunMeasure> findMeasures(Tenant tenant, String runId);

    /**
     * One point per run ({@code limit} at most, the most recent), from oldest to newest. {@code from}/{@code to}
     * optional.
     */
    reactor.core.publisher.Mono<graal.systems.system.RunMeasure.Series> findMeasureSeries(Tenant tenant, String jobId, String name,
                                                                                         Instant from, Instant to, int limit);

    /** The known measure names of the job, 500 at most. */
    Mono<graal.systems.system.RunMeasure.Names> findMeasureNames(Tenant tenant, String jobId);

    /** Deletes the measures stored before {@code before}, for ALL tenants; returns the number of rows. */
    Mono<Long> purgeMeasuresBefore(Instant before);

    /** Deletes log and report of all the runs of the given jobs; returns the number of rows. */
    Mono<Long> deleteForJobs(Tenant tenant, Collection<String> jobIds);

    /** Deletes log and report of a run; returns the number of rows. */
    Mono<Long> deleteForRun(Tenant tenant, String runId);

    /** Deletes log and report of all the tenant's runs; returns the number of rows. */
    Mono<Long> deleteForTenant(Tenant tenant);

    /** Deletes, for ALL tenants, what was stored before {@code before}; returns the number of rows. */
    Mono<Long> purgeBefore(Instant before);
}

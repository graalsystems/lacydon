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

import graal.systems.system.*;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;

import java.time.Instant;

/**
 * The reading of usage series (ADR 0053). {@code metric} is one of
 * {@code graal.systems.system.ResourceMetrics#NAMES}; the domain has already checked it.
 */
public interface MetricRepositoryAdapter {

    boolean isSupported(Tenant tenant);

    Flux<Metric> getMetricsForTenant(Tenant tenant, String metric, Instant from, Instant to);

    Flux<Metric> getMetricsForJob(Tenant tenant, Job job, String metric, Instant from, Instant to);

    Flux<Metric> getMetricsForRun(Tenant tenant, Job job, JobRun jobRun, Infrastructure infrastructure, String metric, Instant from, Instant to);

    Flux<Metric> getMetricsForProject(Tenant tenant, Project project, String metric, Instant from, Instant to);

    /** A workspace (operation {@code getMetricsForWorkspace}, added on 2026-10-10). */
    Flux<Metric> getMetricsForWorkspace(Tenant tenant, Workspace workspace, String metric, Instant from, Instant to);

    /** A serving endpoint (operation {@code getMetricsForEndpoint}, added on 2026-10-10). */
    Flux<Metric> getMetricsForEndpoint(Tenant tenant, Project project, Endpoint endpoint, String metric, Instant from, Instant to);

    /**
     * The MEASURED consumption of each scope (ADR 0089, utilization rate), in the order of {@code scopes}: fine
     * readings and hourly rollup merged as for the series (cut-off {@code least(hour(now - fine), end of
     * rollup)}), an hour never counted twice. {@link MeasuredConsumption#NONE} for a scope never measured.
     */
    reactor.core.publisher.Mono<java.util.List<MeasuredConsumption>> getConsumption(Tenant tenant, java.util.List<MeasuredScope> scopes);
}

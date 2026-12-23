package graal.systems.system.port;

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

public interface MetricManagerInputPort {

    Flux<Metric> getMetricsForTenant(Tenant tenant, String metric, Instant from, Instant to);

    Flux<Metric> getMetricsForJob(Tenant tenant, Job job, String metric, Instant from, Instant to);

    Flux<Metric> getMetricsForRun(Tenant tenant, Job job, JobRun jobRun, String metric, Instant from, Instant to);

    Flux<Metric> getMetricsForProject(Tenant tenant, Project project, String metric, Instant from, Instant to);

    Flux<Metric> getMetricsForWorkspace(Tenant tenant, Workspace workspace, String metric, Instant from, Instant to);

    Flux<Metric> getMetricsForEndpoint(Tenant tenant, Project project, Endpoint endpoint, String metric, Instant from, Instant to);

    /**
     * The measured consumption of each scope, in the order of {@code scopes} (ADR 0089, utilization rate of
     * per-project costs). The usage of the WHOLE tenant: {@code /tenant/admin}, like {@link #getMetricsForTenant}.
     */
    reactor.core.publisher.Mono<java.util.List<MeasuredConsumption>> getConsumption(Tenant tenant, java.util.List<MeasuredScope> scopes);
}

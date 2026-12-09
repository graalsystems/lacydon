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
     * La consommation mesurée de chaque périmètre, dans l'ordre de {@code scopes} (ADR 0089, taux d'utilisation des
     * coûts par projet). L'usage de TOUT le locataire : {@code /tenant/admin}, comme {@link #getMetricsForTenant}.
     */
    reactor.core.publisher.Mono<java.util.List<MeasuredConsumption>> getConsumption(Tenant tenant, java.util.List<MeasuredScope> scopes);
}

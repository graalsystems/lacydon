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
 * La lecture des séries d'usage (ADR 0053). {@code metric} est l'un de
 * {@code graal.systems.system.ResourceMetrics#NAMES} ; le domaine l'a déjà vérifié.
 */
public interface MetricRepositoryAdapter {

    boolean isSupported(Tenant tenant);

    Flux<Metric> getMetricsForTenant(Tenant tenant, String metric, Instant from, Instant to);

    Flux<Metric> getMetricsForJob(Tenant tenant, Job job, String metric, Instant from, Instant to);

    Flux<Metric> getMetricsForRun(Tenant tenant, Job job, JobRun jobRun, Infrastructure infrastructure, String metric, Instant from, Instant to);

    Flux<Metric> getMetricsForProject(Tenant tenant, Project project, String metric, Instant from, Instant to);

    /** Un espace de travail (opération {@code getMetricsForWorkspace}, ajoutée le 2026-10-10). */
    Flux<Metric> getMetricsForWorkspace(Tenant tenant, Workspace workspace, String metric, Instant from, Instant to);

    /** Un endpoint de serving (opération {@code getMetricsForEndpoint}, ajoutée le 2026-10-10). */
    Flux<Metric> getMetricsForEndpoint(Tenant tenant, Project project, Endpoint endpoint, String metric, Instant from, Instant to);

    /**
     * La consommation MESURÉE de chaque périmètre (ADR 0089, taux d'utilisation), dans l'ordre de {@code scopes} :
     * relevés fins et cumul horaire fondus comme pour les séries (coupure {@code least(heure(maintenant - fine), fin du
     * cumul)}), une heure jamais comptée deux fois. {@link MeasuredConsumption#NONE} pour un périmètre jamais relevé.
     */
    reactor.core.publisher.Mono<java.util.List<MeasuredConsumption>> getConsumption(Tenant tenant, java.util.List<MeasuredScope> scopes);
}

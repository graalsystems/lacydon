package graal.systems.system.domain;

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

import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Endpoint;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Metric;
import graal.systems.system.Project;
import graal.systems.system.ResourceMetrics;
import graal.systems.system.Workspace;
import graal.systems.system.adapter.MetricRepositoryAdapter;
import graal.systems.system.port.MetricManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.time.Instant;
import java.util.function.Supplier;

/**
 * Les séries d'usage CPU et mémoire (ADR 0053) : nom de série et fenêtre vérifiés ici, avant toute
 * lecture ; le DROIT de lire le périmètre est celui de sa route.
 *
 * <ul>
 *   <li>run, job : l'appelant a lu le job (et le run) par {@code JobManager}, qui porte le droit ;</li>
 *   <li>projet : lu par {@code ProjectManager} ({@code /project/read}) ;</li>
 *   <li>espace, endpoint : lus par leur gestionnaire ({@code /workspace/read}, {@code /endpoint/read}) ;</li>
 *   <li>locataire : l'usage de TOUT le locataire, comme les usages de facturation —
 *       {@code /tenant/admin}.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class MetricManager implements MetricManagerInputPort {

    private final MetricRepositoryAdapter metricRepositoryAdapter;
    private final RbacService rbacService;

    private static Flux<Metric> checked(String metric, Instant from, Instant to, Supplier<Flux<Metric>> read) {
        try {
            ResourceMetrics.require(metric);
            ResourceMetrics.requireWindow(from, to);
        } catch (RuntimeException e) {
            return Flux.error(e);
        }
        return Flux.defer(read);
    }

    @Override
    public Flux<Metric> getMetricsForTenant(Tenant tenant, String metric, Instant from, Instant to) {
        return checked(metric, from, to, () -> this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(),
                CommonActions.TENANT_ADMIN, this.metricRepositoryAdapter.getMetricsForTenant(tenant, metric, from, to)));
    }

    @Override
    public Flux<Metric> getMetricsForJob(Tenant tenant, Job job, String metric, Instant from, Instant to) {
        return checked(metric, from, to, () -> this.metricRepositoryAdapter.getMetricsForJob(tenant, job, metric, from, to));
    }

    @Override
    public Flux<Metric> getMetricsForRun(Tenant tenant, Job job, JobRun jobRun, String metric, Instant from, Instant to) {
        // L'infrastructure n'entre plus en compte : les relevés portent le run, et un run dont
        // l'infrastructure a été supprimée garde son historique.
        return checked(metric, from, to, () -> this.metricRepositoryAdapter.getMetricsForRun(tenant, job, jobRun, null, metric, from, to));
    }

    @Override
    public Flux<Metric> getMetricsForProject(Tenant tenant, Project project, String metric, Instant from, Instant to) {
        return checked(metric, from, to, () -> this.metricRepositoryAdapter.getMetricsForProject(tenant, project, metric, from, to));
    }

    @Override
    public Flux<Metric> getMetricsForWorkspace(Tenant tenant, Workspace workspace, String metric, Instant from, Instant to) {
        return checked(metric, from, to, () -> this.metricRepositoryAdapter.getMetricsForWorkspace(tenant, workspace, metric, from, to));
    }

    @Override
    public Flux<Metric> getMetricsForEndpoint(Tenant tenant, Project project, Endpoint endpoint, String metric, Instant from, Instant to) {
        return checked(metric, from, to, () -> this.metricRepositoryAdapter.getMetricsForEndpoint(tenant, project, endpoint, metric, from, to));
    }

    @Override
    public reactor.core.publisher.Mono<java.util.List<graal.systems.system.MeasuredConsumption>> getConsumption(
            Tenant tenant, java.util.List<graal.systems.system.MeasuredScope> scopes) {
        if (scopes == null || scopes.isEmpty()) {
            return reactor.core.publisher.Mono.just(java.util.List.of());
        }
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN,
                reactor.core.publisher.Mono.defer(() -> this.metricRepositoryAdapter.getConsumption(tenant, scopes)));
    }
}

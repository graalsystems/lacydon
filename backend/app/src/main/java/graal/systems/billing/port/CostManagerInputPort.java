package graal.systems.billing.port;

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

import graal.systems.billing.Estimation;
import graal.systems.core.CostStats;
import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

import java.time.Instant;

public interface CostManagerInputPort {

    Mono<CostStats> getCostsForTenant(Tenant tenant, Instant from, Instant to);

    Mono<Estimation> getEstimation(Tenant tenant, Estimation estimation);

    Mono<CostStats> getCostsForJob(Tenant tenant, String job, Instant from, Instant to);

    Mono<CostStats> getCostsForWorkflow(Tenant tenant, String workflow, Instant from, Instant to);

    Mono<CostStats> getCostsForJobRun(Tenant tenant, String job, String jobRun, Instant from, Instant to);

    Mono<CostStats> getCostsForWorkflowRun(Tenant tenant, String workflow, String workflowRun, Instant from, Instant to);

    Mono<CostStats> getCostsForProject(Tenant tenant, String project, Instant from, Instant to);

    /** F8.12 (2026-10-10): the cost of each of the tenant's projects over the window, under {@code /tenant/admin}. */
    reactor.core.publisher.Flux<graal.systems.billing.ProjectCost> getCostsByProject(Tenant tenant, Instant from, Instant to);
}

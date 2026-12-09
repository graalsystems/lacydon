package graal.systems.billing.api;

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

import graal.systems.billing.port.CostManagerInputPort;
import graal.systems.core.CostStats;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.date.InstantFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class CostHandler {

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final CostManagerInputPort costManagerInputPort;
    private final InstantFactory instantFactory;

    /**
     * F8.12 (2026-10-10) : {@code GET /costs/projects} — le cout de chaque projet du locataire sur la
     * fenetre {@code from}/{@code to} (365 derniers jours par defaut), du plus cher au moins cher.
     */
    public Mono<ServerResponse> findCostsByProject(ServerRequest request) {
        Instant from = Instants.param(request, "from").orElse(this.instantFactory.now().minus(365, ChronoUnit.DAYS));
        Instant to = Instants.param(request, "to").orElse(this.instantFactory.now());
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.costManagerInputPort.getCostsByProject(tenant, from, to).collectList())
                .flatMap(costs -> ServerResponse.ok().contentType(Constants.DATA_COSTS).bodyValue(costs));
    }

    public Mono<ServerResponse> findCosts(ServerRequest request) {
        Instant from = Instants.param(request, "from").orElse(this.instantFactory.now().minus(365, ChronoUnit.DAYS));
        Instant to = Instants.param(request, "to").orElse(this.instantFactory.now());
        // S0 : `case null` dans un switch était une avant-première JDK 17. Le legacy traitait
        // « paramètre `for` absent » comme « dimension tenant » : c'est écrit ici, à la source.
        String dimension = request.queryParam("for").orElse("tenant");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        {
                            Mono<CostStats> costs =
                                    switch (dimension) {
                                        case "workflow" -> this.costManagerInputPort.getCostsForWorkflow(
                                                tenant,
                                                request.queryParam("workflow").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("workflow")),
                                                from, to);
                                        case "workflowrun" -> this.costManagerInputPort.getCostsForWorkflowRun(
                                                tenant,
                                                request.queryParam("workflow").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("workflow")),
                                                request.queryParam("workflowrun").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("workflowrun")),
                                                from, to);
                                        case "jobrun" -> this.costManagerInputPort.getCostsForJobRun(
                                                tenant,
                                                request.queryParam("job").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("job")),
                                                request.queryParam("jobrun").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("jobrun")),
                                                from, to);
                                        case "job" -> this.costManagerInputPort.getCostsForJob(tenant,
                                                request.queryParam("job").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("job")),
                                                from, to);
                                        case "project" -> this.costManagerInputPort.getCostsForProject(tenant,
                                                request.queryParam("project").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("project")),
                                                from, to);
                                        case "tenant" -> this.costManagerInputPort.getCostsForTenant(tenant, from, to);
                                        default -> Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("for", "one of tenant, project, job, jobrun, workflow, workflowrun", dimension));
                                    };

                            return costs
                                    .flatMap(e -> ServerResponse.ok()
                                            .contentType(Constants.DATA_COSTS)
                                            .bodyValue(e));
                        }
                );
    }
}

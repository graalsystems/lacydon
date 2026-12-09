package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SharedErrorCodes;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.EndpointManagerInputPort;
import graal.systems.system.port.MetricManagerInputPort;
import graal.systems.system.port.ProjectManagerInputPort;
import graal.systems.system.port.WorkspaceManagerInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

/**
 * Les séries d'usage d'un espace de travail et d'un endpoint de serving (ADR 0053, opérations
 * {@code getMetricsForWorkspace} et {@code getMetricsForEndpoint} ajoutées au contrat le 2026-10-10).
 * Mêmes paramètres que les autres opérations {@code metrics} : {@code metric} requis, fenêtre
 * {@code from}/{@code to} (la dernière heure par défaut). L'objet est lu par son gestionnaire, qui
 * porte le droit de lecture : refusé → 403, inexistant → 404.
 */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class UsageMetricsHandler {

    private final MetricManagerInputPort metricManagerInputPort;
    private final WorkspaceManagerInputPort workspaceManagerInputPort;
    private final ProjectManagerInputPort projectManagerInputPort;
    private final EndpointManagerInputPort endpointManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final InstantFactory instantFactory;

    record Window(String metric, Instant from, Instant to) {
    }

    /** {@code metric}, {@code from}, {@code to} : absents → la dernière heure ; illisibles → 400, jamais 500. */
    static Window window(ServerRequest request, Instant now) {
        String metric = request.queryParam("metric").filter(m -> !m.isBlank())
                .orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("metric"));
        Instant to = instant(request.queryParam("to"), "to").orElse(now);
        Instant from = instant(request.queryParam("from"), "from").orElse(to.minus(1, ChronoUnit.HOURS));
        return new Window(metric, from, to);
    }

    private static Optional<Instant> instant(Optional<String> value, String name) {
        try {
            return value.filter(v -> !v.isBlank()).map(Instant::parse);
        } catch (DateTimeParseException e) {
            throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(name, "an ISO-8601 instant", value.orElse(""));
        }
    }

    public Mono<ServerResponse> findWorkspaceMetrics(ServerRequest request) {
        String workspaceId = request.pathVariable("workspace_id");
        return Mono.fromSupplier(() -> window(request, this.instantFactory.now()))
                .flatMap(window -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant -> this.workspaceManagerInputPort.readWorkspace(tenant, workspaceId)
                                .flatMap(workspace -> this.metricManagerInputPort
                                        .getMetricsForWorkspace(tenant, workspace, window.metric(), window.from(), window.to())
                                        .collectList()
                                        .flatMap(points -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(points)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND).contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.WORKSPACE_NOT_FOUND.getError(workspaceId)))));
    }

    public Mono<ServerResponse> findEndpointMetrics(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        String endpointId = request.pathVariable("endpoint_id");
        return Mono.fromSupplier(() -> window(request, this.instantFactory.now()))
                .flatMap(window -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant -> this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project -> this.endpointManagerInputPort.readEndpoint(tenant, project, endpointId)
                                        .flatMap(endpoint -> this.metricManagerInputPort
                                                .getMetricsForEndpoint(tenant, project, endpoint, window.metric(), window.from(), window.to())
                                                .collectList()
                                                .flatMap(points -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(points)))
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND).contentType(Constants.DATA_ERROR)
                                                .bodyValue(StandardErrorCodes.ENDPOINT_NOT_FOUND.getError(endpointId))))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND).contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId)))));
    }
}

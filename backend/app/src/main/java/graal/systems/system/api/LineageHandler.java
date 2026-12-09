package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.LineageManagerInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import static graal.systems.system.api.Constants.DATA_ERROR;
import static graal.systems.system.api.Constants.DATA_LINEAGE;
import static graal.systems.system.api.Constants.DATA_QUALITY;

/**
 * Le lignage et la qualité (lot L07) : jeux connus, graphe d'un jeu (colonnes comprises), événements
 * OpenLineage et rapport qualité d'un run.
 */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class LineageHandler {

    private final LineageManagerInputPort lineage;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;

    private static int integer(ServerRequest request, String name, int fallback) {
        String raw = request.queryParam(name).orElse(null);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.strip());
        } catch (NumberFormatException e) {
            throw graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(name, "integer");
        }
    }

    public Mono<ServerResponse> findDatasets(ServerRequest request) {
        String search = request.queryParam("search").orElse(null);
        int limit = integer(request, "limit", 100);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.lineage.findDatasets(tenant, search, limit).collectList())
                .flatMap(list -> ServerResponse.ok().contentType(DATA_LINEAGE).bodyValue(list));
    }

    public Mono<ServerResponse> findGraph(ServerRequest request) {
        String namespace = request.queryParam("namespace").orElse(null);
        String name = request.queryParam("name").orElse(null);
        int depth = integer(request, "depth", 2);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.lineage.findGraph(tenant, namespace, name, depth))
                .flatMap(g -> ServerResponse.ok().contentType(DATA_LINEAGE).bodyValue(g))
                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND).contentType(DATA_ERROR)
                        .bodyValue(StandardErrorCodes.LINEAGE_DATASET_NOT_FOUND.getError(namespace + " " + name)));
    }

    public Mono<ServerResponse> findRunLineage(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        String runId = request.pathVariable("run_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.lineage.findRunLineage(tenant, jobId, runId))
                .flatMap(events -> ServerResponse.ok().contentType(DATA_LINEAGE).bodyValue(events))
                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND).contentType(DATA_ERROR)
                        .bodyValue(StandardErrorCodes.RUN_NOT_FOUND.getError(runId, jobId)));
    }

    public Mono<ServerResponse> findRunQuality(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        String runId = request.pathVariable("run_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.lineage.findRunQuality(tenant, jobId, runId))
                .flatMap(q -> ServerResponse.ok().contentType(DATA_QUALITY).bodyValue(q))
                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND).contentType(DATA_ERROR)
                        .bodyValue(StandardErrorCodes.RUN_NOT_FOUND.getError(runId, jobId)));
    }
}

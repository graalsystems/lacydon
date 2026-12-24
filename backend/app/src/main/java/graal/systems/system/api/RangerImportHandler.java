package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.port.ProjectManagerInputPort;
import graal.systems.system.port.RangerImportInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

/**
 * {@code POST /projects/{project_id}/imports/ranger} (ADR 0105, lot H9): 200 and the proposals, nothing
 * written.
 */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class RangerImportHandler {

    static final MediaType DATA_RANGER_IMPORT = MediaType.parseMediaType("application/vnd.graal.systems.v1.rangerimport+json;charset=UTF-8");

    private final RangerImportInputPort imports;
    private final ProjectManagerInputPort projects;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;

    public Mono<ServerResponse> importRanger(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.projects.findProjectById(tenant, projectId)
                        .flatMap(project -> this.imports.importRanger(tenant, project, request.bodyToMono(JsonNode.class))
                                .flatMap(report -> ServerResponse.ok().contentType(DATA_RANGER_IMPORT).bodyValue(report)))
                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND).contentType(Constants.DATA_ERROR)
                                .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))));
    }
}

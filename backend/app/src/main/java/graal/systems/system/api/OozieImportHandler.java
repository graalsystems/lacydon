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
import graal.systems.system.OozieImportReport;
import graal.systems.system.OozieImportRequest;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.port.OozieImportInputPort;
import graal.systems.system.port.ProjectManagerInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import static graal.systems.system.api.Constants.DATA_ERROR;

/**
 * {@code POST /projects/{project_id}/imports/oozie} (ADR 0105, lot H5). 200: dry run, or nothing created;
 * 201: at least one job or the workflow created. The project is read first (absent: 404); the write
 * permission, before the body.
 */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class OozieImportHandler {

    static final MediaType DATA_OOZIE_IMPORT = MediaType.parseMediaType("application/vnd.graal.systems.v1.oozieimport+json;charset=UTF-8");

    private final OozieImportInputPort imports;
    private final ProjectManagerInputPort projects;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;

    public Mono<ServerResponse> importOozie(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.projects.findProjectById(tenant, projectId)
                        .flatMap(project -> this.imports.importOozie(tenant, project, request.bodyToMono(OozieImportRequest.class))
                                .flatMap(report -> (created(report) ? ServerResponse.status(HttpStatus.CREATED) : ServerResponse.ok())
                                        .contentType(DATA_OOZIE_IMPORT).bodyValue(report)))
                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND).contentType(DATA_ERROR)
                                .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))));
    }

    static boolean created(OozieImportReport report) {
        return !report.isDryRun() && (Boolean.TRUE.equals(report.getWorkflow() == null ? null : report.getWorkflow().getCreated())
                || report.getJobs().stream().anyMatch(j -> Boolean.TRUE.equals(j.getCreated())));
    }
}

package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Project;
import graal.systems.system.ProjectImportChoices;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.ProjectBundleInputPort;
import graal.systems.system.port.ProjectManagerInputPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Map;
import java.util.function.BiFunction;

/**
 * The definitions of a project as a zip (ADR 0137): {@code GET /projects/{project_id}/export} and
 * {@code POST /projects/{project_id}/imports/project}. The right to write into the project is checked BEFORE the body is
 * received.
 */
@Component
public class ProjectBundleHandler {

    static final MediaType ZIP = MediaType.parseMediaType("application/zip");

    private final ProjectBundleInputPort bundles;
    private final ProjectManagerInputPort projects;
    private final RbacService rbacService;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final ObjectProvider<BuildProperties> build;
    private final int maxArchiveSize;
    private final ProjectArchive.Limits limits;

    @Autowired
    public ProjectBundleHandler(ProjectBundleInputPort bundles, ProjectManagerInputPort projects, RbacService rbacService,
                                TenantWebArgumentResolver tenantWebArgumentResolver, ObjectProvider<BuildProperties> build,
                                @Value("${graal.project.import.max-archive-size:10MB}") DataSize maxArchiveSize,
                                @Value("${graal.project.import.max-entries:2000}") int maxEntries,
                                @Value("${graal.project.import.max-entry-size:2MB}") DataSize maxEntrySize,
                                @Value("${graal.project.import.max-total-size:32MB}") DataSize maxTotalSize,
                                @Value("${graal.project.import.max-depth:64}") int maxDepth,
                                @Value("${graal.project.import.max-references:100000}") int maxReferences) {
        this.bundles = bundles;
        this.projects = projects;
        this.rbacService = rbacService;
        this.tenantWebArgumentResolver = tenantWebArgumentResolver;
        this.build = build;
        this.maxArchiveSize = Math.toIntExact(maxArchiveSize.toBytes());
        this.limits = new ProjectArchive.Limits(maxEntries, Math.toIntExact(maxEntrySize.toBytes()),
                Math.toIntExact(maxTotalSize.toBytes()), maxDepth, maxReferences);
    }

    private Mono<ServerResponse> withProject(ServerRequest request, BiFunction<Tenant, Project, Mono<ServerResponse>> then) {
        String projectId = request.pathVariable("project_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.projects.findProjectById(tenant, projectId)
                        .flatMap(project -> then.apply(tenant, project))
                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND).contentType(Constants.DATA_ERROR)
                                .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))));
    }

    /** {@code summary=true}: what the archive would hold and leave out, as JSON, for a screen that asks before. */
    public Mono<ServerResponse> exportProject(ServerRequest request) {
        boolean summary = request.queryParam("summary").map(Boolean::parseBoolean).orElse(false);
        return withProject(request, (tenant, project) -> this.bundles.export(tenant, project)
                .publishOn(Schedulers.boundedElastic()).flatMap(bundle -> {
            if (summary) {
                return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of(
                        "counts", ProjectArchive.counts(bundle),
                        "left_out", bundle.leftOut(),
                        "requires", ProjectArchive.requires(bundle)));
            }
            BuildProperties properties = this.build.getIfAvailable();
            byte[] zip = ProjectArchive.write(bundle, properties == null ? "unknown" : properties.getVersion());
            return ServerResponse.ok().contentType(ZIP)
                    .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                            .filename(ProjectArchive.safeName(project.getName()) + "-definitions.zip").build().toString())
                    .bodyValue(zip);
        }));
    }

    /** {@code dry_run} (the default) answers the plan; {@code dry_run=false} writes what the plan of {@code expected} said. */
    public Mono<ServerResponse> importProject(ServerRequest request) {
        boolean dryRun = !"false".equalsIgnoreCase(request.queryParam("dry_run").orElse("true"));
        boolean startSchedules = request.queryParam("start_schedules").map(Boolean::parseBoolean).orElse(false);
        String expected = request.queryParam("expected").orElse("");
        ProjectImportChoices choices = new ProjectImportChoices(Map.of(), startSchedules);
        return withProject(request, (tenant, project) -> this.rbacService.doIfPermission(tenant,
                        Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.PROJECT_EDIT), Mono.defer(() -> {
                            if (!dryRun && expected.isBlank()) {
                                return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("expected"));
                            }
                            return body(request).flatMap(bytes -> Mono.fromCallable(() -> ProjectArchive.read(bytes, this.limits))
                                            .subscribeOn(Schedulers.boundedElastic()))
                                    .flatMap(bundle -> dryRun
                                            ? this.bundles.plan(tenant, project, bundle, choices).cast(Object.class)
                                            : this.bundles.apply(tenant, project, bundle, choices, expected).cast(Object.class));
                        }))
                .flatMap(answer -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(ProjectImportResponses.of(answer))))
                .onErrorResume(DataBufferLimitException.class, e -> ServerResponse.status(HttpStatus.CONTENT_TOO_LARGE).build());
    }

    private Mono<byte[]> body(ServerRequest request) {
        return DataBufferUtils.join(request.bodyToFlux(DataBuffer.class), this.maxArchiveSize)
                .map(buffer -> {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes);
                    DataBufferUtils.release(buffer);
                    return bytes;
                })
                .switchIfEmpty(Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("body")));
    }
}

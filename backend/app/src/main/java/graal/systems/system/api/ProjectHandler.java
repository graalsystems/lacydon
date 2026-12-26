package graal.systems.system.api;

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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.github.fge.jsonpatch.JsonPatch;
import graal.systems.core.Tenant;
import graal.systems.system.Job;
import graal.systems.system.Project;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.Workflow;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.MetricManagerInputPort;
import graal.systems.system.port.ProjectManagerInputPort;
import graal.systems.system.port.WorkflowManagerInputPort;
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.ByteBufferBlob;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.date.InstantFactory;
import graal.systems.rest.JsonUtils;
import graal.systems.rest.PageUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyExtractors;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import static graal.systems.system.api.Constants.*;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ProjectHandler {

    private final WorkflowManagerInputPort workflowManagerInputPort;
    private final ProjectManagerInputPort projectManagerInputPort;
    private final JobManagerInputPort jobManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final MetricManagerInputPort metricManagerInputPort;
    private final InstantFactory instantFactory;
    private final ObjectMapper objectMapper;
    private final graal.systems.system.port.IdempotentCreationInputPort idempotentCreationInputPort;

    public Mono<ServerResponse> createJob(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        Optional<String> key;
        try {
            key = graal.systems.system.IdempotencyKeys.parse(request.headers().header(graal.systems.system.IdempotencyKeys.HEADER));
        } catch (graal.systems.core.InternalException invalid) {
            return Mono.error(invalid);
        }
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        // a job is a write into the project: reading it is not enough, and the body is not read before that
                        this.projectManagerInputPort.findProjectToEdit(tenant, projectId)
                                .flatMap(project ->
                                        request.bodyToMono(Job.class)
                                                .doOnError(e -> log.error("Can not deserialize job", e))
                                                .flatMap(job -> {
                                                    job.setScope("user");
                                                    if (key.isEmpty()) {
                                                        return this.jobManagerInputPort.createJob(tenant, project, job)
                                                                .flatMap(m -> ServerResponse.created(
                                                                        request.uriBuilder()
                                                                                .replacePath(request.path().replace("/projects/" + projectId + "/jobs", "/jobs/" + m.getId()))
                                                                                .build())
                                                                .contentType(Constants.DATA_JOB)
                                                                .bodyValue(m));
                                                    }
                                                    return idempotentJob(request, tenant, project, projectId, key.get(), job);
                                                })))
                ;
    }

    private Mono<ServerResponse> createdJob(ServerRequest request, String projectId, Job job) {
        return ServerResponse.created(
                        request
                                .uriBuilder()
                                .replacePath(request.path().replace("/projects/" + projectId + "/jobs", "/jobs/" + job.getId()))
                                .build())
                .contentType(Constants.DATA_JOB)
                .bodyValue(job);
    }

    /**
     * {@code Idempotency-Key}: a replay returns the already created job (200, {@code Idempotent-Replayed: true})
     * instead of creating a second one. The key designates (project, job name).
     */
    private Mono<ServerResponse> idempotentJob(ServerRequest request, Tenant tenant, Project project, String projectId,
                                               String key, Job job) {
        String fingerprint = graal.systems.system.IdempotencyKeys.fingerprint(projectId, job.getName());
        return IdempotentHandling.principal().flatMap(principal ->
                this.idempotentCreationInputPort.execute(tenant, principal, "createJobForProject", key, fingerprint,
                                id -> this.jobManagerInputPort.createJob(tenant, project, job),
                                id -> this.jobManagerInputPort.findJobByJobId(tenant, id))
                        .flatMap(outcome -> switch (outcome) {
                            case graal.systems.system.IdempotentCreation.Outcome.Created<Job> created ->
                                    createdJob(request, projectId, created.value());
                            case graal.systems.system.IdempotentCreation.Outcome.Replayed<Job> replayed ->
                                    IdempotentHandling.replayed(ServerResponse.ok()
                                                    .location(request.uriBuilder()
                                                            .replacePath(request.path().replace("/projects/" + projectId + "/jobs", "/jobs/" + replayed.value().getId()))
                                                            .build())
                                                    .contentType(Constants.DATA_JOB))
                                            .bodyValue(replayed.value());
                            case graal.systems.system.IdempotentCreation.Outcome.InProgress<Job> pending ->
                                    IdempotentHandling.inProgress(pending.retryAfterSeconds());
                        }));
    }

    public Mono<ServerResponse> findProjectById(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(DATA_PROJECT)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                ));
    }

    public Mono<ServerResponse> findProjects(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjects(tenant)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(DATA_PROJECT)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> createProject(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(Project.class)
                                .flatMap(project -> {
                                    project.setScope("user");
                                    return this.projectManagerInputPort.createProject(tenant, project);
                                })
                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                        .contentType(DATA_PROJECT)
                                        .bodyValue(m)))
                ;
    }

    public Mono<ServerResponse> deleteProjectById(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.deleteProjectById(tenant, projectId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                ));
    }

    public Mono<ServerResponse> findJobsByProjectId(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        Optional<String> type = request.queryParam("type");
        Pageable pageRequest = PageUtils.getPageable(request);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        this.jobManagerInputPort.findJobsByProject(tenant, project, type, pageRequest)
                                                .flatMap(m -> ServerResponse.ok()
                                                        .contentType(Constants.DATA_JOB)
                                                        .bodyValue(m))
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                                )));
    }

    public Mono<ServerResponse> findStatsByProjectId(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        this.projectManagerInputPort.getStatsByProject(tenant, project)
                                                .flatMap(m -> ServerResponse.ok()
                                                        .contentType(Constants.DATA_RUNSTATS)
                                                        .bodyValue(m))
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                                )));
    }

    public Mono<ServerResponse> findMetricsByProjectId(ServerRequest request) {
        String project_id = request.pathVariable("project_id");

        Instant from = request.queryParam("from").map(m -> Instant.parse(m)).orElse(this.instantFactory.now().minus(1, ChronoUnit.HOURS));
        Instant to = request.queryParam("to").map(m -> Instant.parse(m)).orElse(this.instantFactory.now());
        String metric = request.queryParam("metric").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("metric"));

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, project_id)
                                .flatMap(p -> this.metricManagerInputPort.getMetricsForProject(tenant, p, metric, from, to)
                                        .collectList()
                                        .flatMap(e -> ServerResponse.ok()
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .bodyValue(e)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(project_id))
                                ));
    }

    private Project applyPatchToProject(JsonPatch patch, Project targetProject) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetProject, Project.class);
    }

    public Mono<ServerResponse> updateProject(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        request.bodyToMono(JsonNode.class)
                                                .map(JsonUtils::toJsonPatch)
                                                .flatMap(p ->
                                                        this.projectManagerInputPort.updateProject(tenant, project, applyPatchToProject(p, project))
                                                                .flatMap(e -> ServerResponse.ok()
                                                                        .contentType(Constants.DATA_PROJECT)
                                                                        .bodyValue(e))))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                ));
    }

    public Mono<ServerResponse> findLatestRunsByProjectId(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        String numberStr = request.queryParam("number").orElse("5");
        Optional<String> status = request.queryParam("status");
        Optional<String> externalRef;
        try {
            externalRef = graal.systems.system.ExternalRefs.filter(request.queryParam("external_ref"));
        } catch (graal.systems.core.InternalException invalid) {
            return Mono.error(invalid);
        }
        int number;
        try {
            number = Integer.valueOf(numberStr);
        } catch (NumberFormatException e) {
            return ServerResponse.status(HttpStatus.BAD_REQUEST)
                    .contentType(DATA_ERROR)
                    .bodyValue(SharedErrorCodes.WRONG_TYPE_PARAMETER.getError("number", "integer", numberStr));
        }

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        this.jobManagerInputPort.findLatestRunsByProject(tenant, project, number, status, externalRef)
                                                .collectList()
                                                .flatMap(m -> ServerResponse.ok()
                                                        .contentType(DATA_RUN_WITH_JOB)
                                                        .bodyValue(m)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                ))
                ;
    }

    public Mono<ServerResponse> createWorkflow(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        request.bodyToMono(Workflow.class)
                                                .flatMap(workflow -> {
                                                    //TODO job setSchedule here ????
                                                    //job.setSchedule(schedule);
                                                    return this.workflowManagerInputPort.createWorkflow(tenant, project, workflow);
                                                })
                                                .flatMap(m -> ServerResponse.created(
                                                                request
                                                                        .uriBuilder()
                                                                        .replacePath(request.path().replace("/projects/" + projectId + "/workflows", "/workflows/" + m.getId()))
                                                                        .build())
                                                        .contentType(DATA_WORKFLOW)
                                                        .bodyValue(m))))
                ;
    }

    public Mono<ServerResponse> findWorkflowsByProjectId(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        Pageable pageRequest = PageUtils.getPageable(request);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        this.workflowManagerInputPort.findWorkflowsByProject(tenant, project, pageRequest)
                                                .flatMap(m -> ServerResponse.ok()
                                                        .contentType(DATA_WORKFLOW)
                                                        .bodyValue(m))
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                                )));
    }

    public Mono<ServerResponse> findBannerByProjectId(ServerRequest request) {
        String project_id = request.pathVariable("project_id");

        String size = request.queryParam("size").orElse("small");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, project_id)
                                .flatMap(p -> this.projectManagerInputPort.findBanner(tenant, p, size)
                                        .flatMap(m -> ServerResponse
                                                .ok()
                                                .contentType(MediaType.asMediaType(m.getMetadata().getContentType()))
                                                .contentLength(m.getMetadata().getSize())
                                                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + m.getMetadata().getFilename() + "\"")
                                                .body(BodyInserters.fromPublisher(m.toDataBuffer(), DataBuffer.class))
                                        )
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(project_id))
                                        )));
    }

    public Mono<ServerResponse> updateBannerByProjectId(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        this.projectManagerInputPort.updateBanner(tenant, project,
                                                request.body(BodyExtractors.toParts())
                                                        .ofType(FilePart.class)
                                                        .map(part -> {
                                                            ByteBufferBlob blob = new ByteBufferBlob();
                                                            blob.setData(part.content());
                                                            BlobMetadata metadata = new BlobMetadata();
                                                            metadata.setFilename(part.headers().getContentDisposition().getFilename());
                                                            metadata.setSize(part.headers().getContentLength());
                                                            metadata.setContentType(part.headers().getContentType());
                                                            blob.setMetadata(metadata);
                                                            return blob;
                                                        }))
                                                // Mono<Void>: `then`, not `flatMap` — a Mono<Void> emits nothing,
                                                // the flatMap never executed and the switchIfEmpty below
                                                // answered 404 PROJECT_NOT_FOUND to a successfully uploaded banner
                                                // (2026-10-25). The 404 now only applies to a project not found.
                                                // 201 as the contract says (`uploadBanner`): the original 202 was
                                                // never returned, no client depends on it.
                                                .then(ServerResponse.status(HttpStatus.CREATED).build()))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                ));
    }
}

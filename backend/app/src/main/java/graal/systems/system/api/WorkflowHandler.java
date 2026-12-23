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
import graal.systems.system.WorkflowRun;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.Workflow;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.adapter.SlaRepositoryAdapter;
import graal.systems.system.port.RunStatsInputPort;
import graal.systems.system.port.WorkflowManagerInputPort;
import graal.systems.core.date.InstantFactory;
import graal.systems.rest.JsonUtils;
import graal.systems.rest.PageUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import static graal.systems.system.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class WorkflowHandler {

    private final WorkflowManagerInputPort workflowManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final RunStatsInputPort runStatsEnricher;
    private final ObjectMapper objectMapper;
    private final InstantFactory instantFactory;

    public Mono<ServerResponse> findWorkflowById(ServerRequest request) {
        String workflowId = request.pathVariable("workflow_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.workflowManagerInputPort.findWorkflowById(tenant, workflowId)
                                .flatMap(m ->
                                        ServerResponse.ok()
                                                .contentType(Constants.DATA_WORKFLOW)
                                                .bodyValue(m)
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.WORKFLOW_NOT_FOUND.getError(workflowId))
                                ));
    }

    public Mono<ServerResponse> findWorkflows(ServerRequest request) {
        Pageable pageRequest = PageUtils.getPageable(request);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.workflowManagerInputPort.findWorkflows(tenant, pageRequest)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_WORKFLOW)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> deleteWorkflowById(ServerRequest request) {
        String workflowId = request.pathVariable("workflow_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.workflowManagerInputPort.deleteWorkflowById(tenant, workflowId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.WORKFLOW_NOT_FOUND.getError(workflowId))
                                ));
    }

    private Workflow applyPatchToWorkflow(JsonPatch patch, Workflow targetWorkflow) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetWorkflow, Workflow.class);
    }

    public Mono<ServerResponse> updateRun(ServerRequest request) {
        String workflowId = request.pathVariable("workflow_id");
        String runId = request.pathVariable("run_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.workflowManagerInputPort.findWorkflowById(tenant, workflowId)
                                .flatMap(j -> this.workflowManagerInputPort.findRunByWorkflowIdAndRunId(tenant, workflowId, runId)
                                        .flatMap(r ->
                                                request.bodyToMono(JsonNode.class)
                                                        .map(JsonUtils::toJsonPatch)
                                                        .flatMap(p ->
                                                                this.workflowManagerInputPort.updateRun(tenant, j, r, applyPatchToRun(p, r))
                                                                        .flatMap(e -> ServerResponse.ok()
                                                                                .contentType(runMediaType(request))
                                                                                .bodyValue(e))))
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .bodyValue(StandardErrorCodes.RUN_NOT_FOUND.getError(workflowId, runId))
                                        )));
    }

    /**
     * `workflowrun+json` to whoever asks for it; otherwise `jobrun+json`, the type the contract declared alone for
     * this response.
     */
    static MediaType runMediaType(ServerRequest request) {
        boolean workflowRun = request.headers().accept().stream()
                .anyMatch(accepted -> !accepted.isWildcardType() && accepted.isCompatibleWith(Constants.DATA_WORKFLOW_RUN));
        return workflowRun ? Constants.DATA_WORKFLOW_RUN : Constants.DATA_JOB_RUN;
    }

    private WorkflowRun applyPatchToRun(JsonPatch patch, WorkflowRun targetWorkflowRun) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetWorkflowRun, WorkflowRun.class);
    }
    
    public Mono<ServerResponse> updateWorkflow(ServerRequest request) {
        String workflowId = request.pathVariable("workflow_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.workflowManagerInputPort.findWorkflowById(tenant, workflowId)
                                .flatMap(workflow ->
                                        request.bodyToMono(JsonNode.class)
                                                .map(JsonUtils::toJsonPatch)
                                                .flatMap(p ->
                                                        this.workflowManagerInputPort.updateWorkflow(tenant, workflow, applyPatchToWorkflow(p, workflow))
                                                                .flatMap(e -> ServerResponse.ok()
                                                                        .contentType(Constants.DATA_WORKFLOW)
                                                                        .bodyValue(e))))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.WORKFLOW_NOT_FOUND.getError(workflowId))
                                ));
    }

    public Mono<ServerResponse> findRunsByWorkflowId(ServerRequest request) {
        String workflowId = request.pathVariable("workflow_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.workflowManagerInputPort.findRunsByWorkflowId(tenant, workflowId)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_WORKFLOW_RUN)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.WORKFLOW_NOT_FOUND.getError(workflowId))
                                ));
    }

    public Mono<ServerResponse> findRunByWorkflowIdAndRunId(ServerRequest request) {
        String workflowId = request.pathVariable("workflow_id");
        String runId = request.pathVariable("run_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.workflowManagerInputPort.findRunByWorkflowIdAndRunId(tenant, workflowId, runId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_WORKFLOW_RUN)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.RUN_NOT_FOUND.getError(workflowId, runId))
                                ));
    }

    public Mono<ServerResponse> deleteRunByWorkflowIdAndRunId(ServerRequest request) {
        String workflowId = request.pathVariable("workflow_id");
        String runId = request.pathVariable("run_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.workflowManagerInputPort.deleteRunByWorkflowIdAndRunId(tenant, workflowId, runId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.RUN_NOT_FOUND.getError(workflowId, runId))
                                ));
    }

    public Mono<ServerResponse> createRunForWorkflow(ServerRequest request) {
        String workflowId = request.pathVariable("workflow_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(WorkflowRun.class)
                                .flatMap(r -> this.workflowManagerInputPort.createRunForWorkflow(tenant, workflowId, r))
                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                        .contentType(Constants.DATA_JOB_RUN)
                                        .bodyValue(m)
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.WORKFLOW_NOT_FOUND.getError(workflowId))
                                ));
    }

    public Mono<ServerResponse> rerunWorkflowRun(ServerRequest request) {
        String workflowId = request.pathVariable("workflow_id");
        String runId = request.pathVariable("run_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.workflowManagerInputPort.rerunWorkflowRun(tenant, workflowId, runId)
                        .flatMap(m -> ServerResponse.created(request.uriBuilder().replacePath(
                                        "/workflows/" + workflowId + "/runs/" + m.getId()).build())
                                .contentType(Constants.DATA_WORKFLOW_RUN)
                                .bodyValue(m))
                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                .contentType(Constants.DATA_ERROR)
                                .bodyValue(StandardErrorCodes.WORKFLOW_NOT_FOUND.getError(workflowId))));
    }

    public Mono<ServerResponse> findStatsByWorkflowId(ServerRequest request) {
        String workflowId = request.pathVariable("workflow_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.workflowManagerInputPort.findWorkflowById(tenant, workflowId)
                                .flatMap(j -> this.workflowManagerInputPort.getStatsByWorkflowId(tenant, j)
                                        .flatMap(m -> this.runStatsEnricher.enrich(tenant, SlaRepositoryAdapter.Kind.WORKFLOW, j.getId(), m,
                                                RunStatsInputPort.windowDays(request.queryParam("window_days"))))
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_RUNSTATS)
                                                .bodyValue(m)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.WORKFLOW_NOT_FOUND.getError(workflowId))
                                ));
    }
}

// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.api;

import graal.systems.core.InternalException;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowStepDecision;
import graal.systems.system.port.ProjectManagerInputPort;
import graal.systems.system.port.WorkflowManagerInputPort;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/**
 * ADR 0102 : the decision on an approval step and the validation of a workflow definition. Rights before the body
 * (the managers check the right, then read what they were given).
 */
@Component
public class WorkflowStepsHandler {

    private final WorkflowManagerInputPort workflows;
    private final ProjectManagerInputPort projects;
    private final TenantWebArgumentResolver tenants;

    public WorkflowStepsHandler(WorkflowManagerInputPort workflows, ProjectManagerInputPort projects, TenantWebArgumentResolver tenants) {
        this.workflows = workflows;
        this.projects = projects;
        this.tenants = tenants;
    }

    public Mono<ServerResponse> decide(ServerRequest request) {
        String workflowId = request.pathVariable("workflow_id");
        String runId = request.pathVariable("run_id");
        String taskName = request.pathVariable("task_name");
        return this.tenants.getTenant(request)
                // The body is only read AFTER the permission (the manager subscribes to it once the permission is checked).
                .flatMap(tenant -> this.workflows.decideStep(tenant, workflowId, runId, taskName, request.bodyToMono(WorkflowStepDecision.class)))
                .map(BackfillHandler::step)
                .flatMap(step -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(step))
                .onErrorResume(InternalException.class, BackfillHandler::notFound);
    }

    public Mono<ServerResponse> validate(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.projects.findProjectById(tenant, projectId)
                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.PROJECT_NOT_FOUND.wrapAsException(projectId)))
                        .flatMap(project -> request.bodyToMono(Workflow.class)
                                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.WORKFLOW_INVALID.wrapAsException("empty body")))
                                .flatMap(workflow -> this.workflows.validateWorkflow(tenant, project, workflow))))
                .flatMap(validation -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(validation))
                .onErrorResume(InternalException.class, BackfillHandler::notFound);
    }

    public Mono<ServerResponse> revisions(ServerRequest request) {
        String workflowId = request.pathVariable("workflow_id");
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.workflows.findRevisions(tenant, workflowId).collectList())
                .flatMap(list -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(list))
                .onErrorResume(InternalException.class, WorkflowStepsHandler::notFound);
    }

    public Mono<ServerResponse> revision(ServerRequest request) {
        String workflowId = request.pathVariable("workflow_id");
        int number;
        try {
            number = Integer.parseInt(request.pathVariable("revision"));
        } catch (NumberFormatException e) {
            return notFound(StandardErrorCodes.WORKFLOW_REVISION_NOT_FOUND.wrapAsException(request.pathVariable("revision"), workflowId));
        }
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.workflows.findRevision(tenant, workflowId, number))
                .flatMap(revision -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(revision))
                .onErrorResume(InternalException.class, WorkflowStepsHandler::notFound);
    }

    /** 404 for the workflow and the revision, as the other orchestration routes. */
    static Mono<ServerResponse> notFound(InternalException e) {
        if (e.getError() != null && ("WORKFLOW_REVISION_NOT_FOUND".equals(e.getError().getCode()) || "WORKFLOW_NOT_FOUND".equals(e.getError().getCode()))) {
            return ServerResponse.status(org.springframework.http.HttpStatus.NOT_FOUND).contentType(Constants.DATA_ERROR).bodyValue(e.getError());
        }
        return BackfillHandler.notFound(e);
    }
}

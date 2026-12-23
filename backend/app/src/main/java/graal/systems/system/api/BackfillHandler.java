// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.api;

import graal.systems.core.InternalException;
import graal.systems.system.Backfill;
import graal.systems.system.PlannedJob;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.BackfillManagerInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.Set;

/**
 * The backfills of a job or a workflow (2026-10-06): {@code POST} (201), {@code GET} and
 * {@code DELETE} (202, cancellation: the backfill stays readable, status {@code cancelled}).
 *
 * <p>The body is read BEFORE the permission check, but it does not depend on the target: an unreadable body
 * returns the same 400 for an existing target or not (no oracle, {@code RightBeforeValidationTest});
 * validation of the CONTENT (dates, bounds) comes after the permission, in {@code BackfillManager}.
 */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class BackfillHandler {

    static final Set<String> NOT_FOUND = Set.of("JOB_NOT_FOUND", "WORKFLOW_NOT_FOUND", "BACKFILL_NOT_FOUND", "RUN_NOT_FOUND");

    private final BackfillManagerInputPort backfillManagerInputPort;
    private final graal.systems.system.port.WorkflowManagerInputPort workflowManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;

    private static String target(ServerRequest request, String kind) {
        return request.pathVariable(PlannedJob.WORKFLOW.equals(kind) ? "workflow_id" : "job_id");
    }

    public Mono<ServerResponse> createBackfill(ServerRequest request, String kind) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> request.bodyToMono(Backfill.class)
                        .defaultIfEmpty(new Backfill())
                        .flatMap(body -> this.backfillManagerInputPort.createBackfill(tenant, kind, target(request, kind), body)))
                .flatMap(b -> ServerResponse.created(request.uriBuilder().pathSegment(b.getId()).build())
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(b))
                .onErrorResume(InternalException.class, BackfillHandler::notFound);
    }

    public Mono<ServerResponse> findBackfills(ServerRequest request, String kind) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.backfillManagerInputPort.findBackfills(tenant, kind, target(request, kind)).collectList())
                .flatMap(list -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(list))
                .onErrorResume(InternalException.class, BackfillHandler::notFound);
    }

    /**
     * The step attempts of a workflow run (2026-10-10). An absent run, or one of a workflow that
     * the caller cannot read, returns 404 {@code RUN_NOT_FOUND}: the same response, no oracle.
     */
    public Mono<ServerResponse> findRunSteps(ServerRequest request) {
        String workflowId = request.pathVariable("workflow_id");
        String runId = request.pathVariable("run_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.workflowManagerInputPort.findRunByWorkflowIdAndRunId(tenant, workflowId, runId)
                        .switchIfEmpty(Mono.error(() -> graal.systems.system.StandardErrorCodes.RUN_NOT_FOUND.wrapAsException(runId, workflowId)))
                        .flatMap(run -> this.workflowManagerInputPort.findRunSteps(tenant, workflowId, runId).map(BackfillHandler::step).collectList()))
                .flatMap(list -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(list))
                .onErrorResume(InternalException.class, BackfillHandler::notFound);
    }

    static java.util.Map<String, Object> step(graal.systems.system.WorkflowRunStep step) {
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("task_name", step.taskName());
        out.put("attempt", step.attempt());
        if (step.jobId() != null) {
            out.put("job_id", step.jobId());
        }
        if (step.jobRunId() != null) {
            out.put("job_run_id", step.jobRunId());
        }
        out.put("status", step.status());
        if (step.error() != null) {
            out.put("error", step.error());
        }
        if (step.outputs() != null && !step.outputs().isEmpty()) {
            out.put("outputs", step.outputs());
        }
        if (step.progress() != null) {
            out.put("progress", step.progress());
        }
        if (step.created() != null) {
            out.put("created", step.created().toString());
        }
        if (step.updated() != null) {
            out.put("updated", step.updated().toString());
        }
        return out;
    }

    public Mono<ServerResponse> findBackfill(ServerRequest request, String kind) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.backfillManagerInputPort.findBackfill(tenant, kind, target(request, kind), request.pathVariable("backfill_id")))
                .flatMap(b -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(b))
                .onErrorResume(InternalException.class, BackfillHandler::notFound);
    }

    public Mono<ServerResponse> cancelBackfill(ServerRequest request, String kind) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.backfillManagerInputPort.cancelBackfill(tenant, kind, target(request, kind), request.pathVariable("backfill_id")))
                .flatMap(b -> ServerResponse.accepted().contentType(MediaType.APPLICATION_JSON).bodyValue(b))
                .onErrorResume(InternalException.class, BackfillHandler::notFound);
    }

    /** An absent target or backfill: explicit 404; any other error follows the single handler. */
    static Mono<ServerResponse> notFound(InternalException e) {
        if (e.getError() != null && NOT_FOUND.contains(e.getError().getCode())) {
            return ServerResponse.status(HttpStatus.NOT_FOUND).contentType(Constants.DATA_ERROR).bodyValue(e.getError());
        }
        return Mono.error(e);
    }
}

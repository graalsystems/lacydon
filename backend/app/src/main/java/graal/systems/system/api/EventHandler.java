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

import graal.systems.system.Event;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.EventManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import graal.systems.system.port.WorkflowManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class EventHandler {

    private final EventManagerInputPort eventManagerInputPort;
    private final TenantManagerInputPort tenantManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final JobManagerInputPort jobManagerInputPort;
    private final WorkflowManagerInputPort workflowManagerInputPort;

    public Mono<ServerResponse> findRunEventsByRunId(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        String runId = request.pathVariable("run_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.jobManagerInputPort.findJobByJobId(tenant, jobId)
                                .flatMap(j -> this.jobManagerInputPort.findRunByJobIdAndRunId(tenant, jobId, runId)
                                        .flatMap(r -> this.eventManagerInputPort.findJobRunEventsForObjectTypeAndId(tenant, j, r, "run", runId)
                                                .collectList()
                                                .flatMap(m -> ServerResponse.ok()
                                                        .contentType(Constants.DATA_EVENT)
                                                        .bodyValue(m))
                                        )
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(Constants.DATA_ERROR)
                                                .bodyValue(StandardErrorCodes.RUN_NOT_FOUND.getError(jobId, runId))
                                        )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.JOB_NOT_FOUND.getError(jobId))
                                )
                );
    }

    public Mono<ServerResponse> findWorkflowRunEventsByRunId(ServerRequest request) {
        String workflowId = request.pathVariable("workflow_id");
        String runId = request.pathVariable("run_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.workflowManagerInputPort.findWorkflowById(tenant, workflowId)
                                .flatMap(workflow -> this.workflowManagerInputPort.findRunByWorkflowIdAndRunId(tenant, workflowId, runId)
                                        .flatMap(run -> this.eventManagerInputPort.findWorkflowRunEventsForObjectTypeAndId(tenant, workflow, run, "workflowrun", runId)
                                                .collectList()
                                                .flatMap(m -> ServerResponse.ok()
                                                        .contentType(Constants.DATA_EVENT)
                                                        .bodyValue(m))
                                        )
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(Constants.DATA_ERROR)
                                                .bodyValue(StandardErrorCodes.RUN_NOT_FOUND.getError(workflowId, runId))
                                        )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.WORKFLOW_NOT_FOUND.getError(workflowId))
                                )
                );
    }

    public Mono<ServerResponse> createRunEventForRunId(ServerRequest request) {
        return request.bodyToMono(Event.class)
                // The tenant comes from the BODY: absent, explicit 400 (before: bind(null), 500).
                .flatMap(e -> e.getTenantId() == null || e.getTenantId().isBlank()
                        ? Mono.error(graal.systems.core.SharedErrorCodes.MISSING_PARAMETER.wrapAsException("tenant_id"))
                        : Mono.just(e))
                .flatMap(e -> this.tenantManagerInputPort.findTenantById(e.getTenantId())
                        .flatMap(tenant -> this.eventManagerInputPort.createEventForObjectTypeAndId(tenant, e))
                        .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                .contentType(Constants.DATA_EVENT)
                                .bodyValue(m)
                        ).switchIfEmpty(ServerResponse.status(HttpStatus.UNPROCESSABLE_ENTITY)
                                .contentType(Constants.DATA_ERROR)
                                .bodyValue(StandardErrorCodes.EVENT_ALREADY_PROCESSED.getError())
                        ));
    }

    public Mono<ServerResponse> createWorkflowRunEventForRunId(ServerRequest request) {
        return request.bodyToMono(Event.class)
                // The tenant comes from the BODY: absent, explicit 400 (before: bind(null), 500).
                .flatMap(e -> e.getTenantId() == null || e.getTenantId().isBlank()
                        ? Mono.error(graal.systems.core.SharedErrorCodes.MISSING_PARAMETER.wrapAsException("tenant_id"))
                        : Mono.just(e))
                .flatMap(e -> this.tenantManagerInputPort.findTenantById(e.getTenantId())
                        .flatMap(tenant -> this.eventManagerInputPort.createEventForObjectTypeAndId(tenant, e))
                        .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                .contentType(Constants.DATA_EVENT)
                                .bodyValue(m)
                        ));
    }
}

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
import graal.systems.system.*;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.ExperimentManagerInputPort;
import graal.systems.system.port.ProjectManagerInputPort;
import graal.systems.core.SharedErrorCodes;
import graal.systems.rest.JsonUtils;
import graal.systems.rest.PageUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.Optional;

import static graal.systems.system.api.Constants.DATA_EXPERIMENT;
import static graal.systems.system.api.Constants.DATA_ERROR;


@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ExperimentHandler {
    private final ExperimentManagerInputPort experimentManagerInputPort;
    private final ProjectManagerInputPort projectManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final ObjectMapper objectMapper;

    public Mono<ServerResponse> findExperiments(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        Optional<String> name = request.queryParam("name");
        Pageable pageRequest = PageUtils.getPageable(request);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        this.experimentManagerInputPort.findExperiments(tenant, project, pageRequest, name)
                                                .flatMap(m -> ServerResponse.ok()
                                                        .contentType(Constants.DATA_EXPERIMENT)
                                                        .bodyValue(m)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                )
                );
    }

    public Mono<ServerResponse> findExperimentById(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        String experimentId = request.pathVariable("experiment_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        this.experimentManagerInputPort.findExperimentById(tenant, project, experimentId)
                                                .flatMap(m -> ServerResponse.ok()
                                                        .contentType(Constants.DATA_EXPERIMENT)
                                                        .bodyValue(m))
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.EXPERIMENT_NOT_FOUND.getError(experimentId))
                                                ))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                )
                );
    }

    public Mono<ServerResponse> createExperiment(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        request.bodyToMono(Experiment.class)
                                                .flatMap(experiment -> this.experimentManagerInputPort.createExperiment(tenant, project, experiment))
                                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                                        .contentType(Constants.DATA_EXPERIMENT)
                                                        .bodyValue(m)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                )
                );
    }

    public Mono<ServerResponse> deleteExperimentById(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        String experimentId = request.pathVariable("experiment_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        this.experimentManagerInputPort.deleteExperimentById(tenant, project, experimentId)
                                                .flatMap(m -> ServerResponse.accepted().build())
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.EXPERIMENT_NOT_FOUND.getError(experimentId))
                                                ))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                )
                );
    }


    private Experiment applyPatchToExperiment(JsonPatch patch, Experiment targetExperiment) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetExperiment, Experiment.class);
    }

    public Mono<ServerResponse> updateExperiment(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        String experimentId = request.pathVariable("experiment_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        this.experimentManagerInputPort.findExperimentById(tenant, project, experimentId)
                                                .flatMap(experiment ->
                                                        request.bodyToMono(JsonNode.class)
                                                                .map(JsonUtils::toJsonPatch)
                                                                .flatMap(p ->
                                                                        this.experimentManagerInputPort.updateExperiment(tenant, project, experiment, applyPatchToExperiment(p, experiment))
                                                                                .flatMap(e -> ServerResponse.ok()
                                                                                        .contentType(DATA_EXPERIMENT)
                                                                                        .bodyValue(e))))
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.EXPERIMENT_NOT_FOUND.getError(experimentId))
                                                ))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                )
                );
    }
    public Mono<ServerResponse> findExperimentRunById(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        String experimentId = request.pathVariable("experiment_id");
        String runId = request.pathVariable("run_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        {
                                            Mono<Experiment> experiment;
                                            if("_".equals(experimentId)) {
                                                experiment = this.experimentManagerInputPort.findExperimentByRunId(tenant, project, runId);
                                            } else {
                                                experiment = this.experimentManagerInputPort.findExperimentById(tenant, project, experimentId);
                                            }
                                            return experiment
                                                    .flatMap(exp ->
                                                            this.experimentManagerInputPort.findExperimentRunById(tenant, project, exp, runId)
                                                                    .flatMap(m -> ServerResponse.ok()
                                                                            .contentType(Constants.DATA_EXPERIMENTRUN)
                                                                            .bodyValue(m))
                                                                    .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                                            .contentType(Constants.DATA_ERROR)
                                                                            .bodyValue(StandardErrorCodes.EXPERIMENT_RUN_NOT_FOUND.getError(runId)))
                                                    )
                                                    .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                            .contentType(Constants.DATA_ERROR)
                                                            .bodyValue(StandardErrorCodes.EXPERIMENT_NOT_FOUND.getError(experimentId)));
                                        }
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId)))
                );
    }

    public Mono<ServerResponse> deleteExperimentRunById(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        String experimentId = request.pathVariable("experiment_id");
        String runId = request.pathVariable("run_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        {
                                            Mono<Experiment> experiment;
                                            if("_".equals(experimentId)) {
                                                experiment = this.experimentManagerInputPort.findExperimentByRunId(tenant, project, runId);
                                            } else {
                                                experiment = this.experimentManagerInputPort.findExperimentById(tenant, project, experimentId);
                                            }
                                            return experiment
                                                    .flatMap(exp ->
                                                            this.experimentManagerInputPort.deleteExperimentRunById(tenant, project, exp, runId)
                                                                    .flatMap(m -> ServerResponse.accepted().build())
                                                                    .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                                            .contentType(Constants.DATA_ERROR)
                                                                            .bodyValue(StandardErrorCodes.EXPERIMENT_RUN_NOT_FOUND.getError(runId))
                                                                    )
                                                    )
                                                    .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                            .contentType(Constants.DATA_ERROR)
                                                            .bodyValue(StandardErrorCodes.EXPERIMENT_NOT_FOUND.getError(experimentId)));
                                        }
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId)))
                );
    }

    public Mono<ServerResponse> createRunForExperiment(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        String experimentId = request.pathVariable("experiment_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        this.experimentManagerInputPort.findExperimentById(tenant, project, experimentId)
                                                .flatMap(experiment ->
                                                        request.bodyToMono(ExperimentRun.class)
                                                                .flatMap(run -> this.experimentManagerInputPort.createRunForExperiment(tenant, project, experiment, run))
                                                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                                                        .contentType(Constants.DATA_EXPERIMENTRUN)
                                                                        .bodyValue(m)
                                                                ))
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.EXPERIMENT_NOT_FOUND.getError(experimentId)))
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId)))
                );
    }

    public Mono<ServerResponse> updateExperimentRun(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        String experimentId = request.pathVariable("experiment_id");
        String runId = request.pathVariable("run_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        {
                                            Mono<Experiment> experiment;
                                            if("_".equals(experimentId)) {
                                                experiment = this.experimentManagerInputPort.findExperimentByRunId(tenant, project, runId);
                                            } else {
                                                experiment = this.experimentManagerInputPort.findExperimentById(tenant, project, experimentId);
                                            }
                                            return experiment
                                                    .flatMap(exp ->
                                                            this.experimentManagerInputPort.findExperimentRunById(tenant, project, exp, runId)
                                                                    .flatMap(run ->
                                                                            request.bodyToMono(JsonNode.class)
                                                                                    .map(JsonUtils::toJsonPatch)
                                                                                    .flatMap(p -> this.experimentManagerInputPort.updateExperimentRun(tenant, project, run, applyPatchToExperimentRun(p, run))
                                                                                            .flatMap(e -> ServerResponse.ok()
                                                                                                    .contentType(Constants.DATA_EXPERIMENTRUN)
                                                                                                    .bodyValue(e)
                                                                                            )
                                                                                    )
                                                                    )
                                                                    .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                                            .contentType(Constants.DATA_ERROR)
                                                                            .bodyValue(StandardErrorCodes.EXPERIMENT_RUN_NOT_FOUND.getError(runId)))
                                                    )
                                                    .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                            .contentType(Constants.DATA_ERROR)
                                                            .bodyValue(StandardErrorCodes.EXPERIMENT_NOT_FOUND.getError(experimentId)));
                                        }
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId)))
                );
    }

    private ExperimentRun applyPatchToExperimentRun(JsonPatch patch, ExperimentRun targetExperimentRun) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetExperimentRun, ExperimentRun.class);
    }

    public Mono<ServerResponse> findRunsForExperiment(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        String experimentId = request.pathVariable("experiment_id");
        Pageable pageRequest = PageUtils.getPageable(request);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        this.experimentManagerInputPort.findExperimentById(tenant, project, experimentId)
                                                .flatMap(experiment ->
                                                        this.experimentManagerInputPort.findRunsForExperiment(tenant, project, experiment, pageRequest)
                                                                .flatMap(m -> ServerResponse.ok()
                                                                        .contentType(Constants.DATA_EXPERIMENTRUN)
                                                                        .bodyValue(m)))
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.EXPERIMENT_NOT_FOUND.getError(experimentId))
                                                )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                )
                );
    }

    public Mono<ServerResponse> logExperimentRunMetric(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        String experimentId = request.pathVariable("experiment_id");
        String runId = request.pathVariable("run_id");
        String key = request.queryParam("key").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("key"));
        Double value = Double.valueOf(request.queryParam("value").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("value")));
        Long step = Long.valueOf(request.queryParam("step").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("step")));
        Long timestamp = Long.valueOf(request.queryParam("timestamp").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("timestamp")));

        RunMetric runMetric = new RunMetric();
        runMetric.setRunId(runId);
        runMetric.setKey(key);
        runMetric.setValue(value);
        runMetric.setTimestamp(timestamp);
        runMetric.setStep(step);

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        {
                                            Mono<Experiment> experiment;
                                            if("_".equals(experimentId)) {
                                                experiment = this.experimentManagerInputPort.findExperimentByRunId(tenant, project, runId);
                                            } else {
                                                experiment = this.experimentManagerInputPort.findExperimentById(tenant, project, experimentId);
                                            }
                                            return experiment
                                                    .flatMap(exp ->
                                                            this.experimentManagerInputPort.findExperimentRunById(tenant, project, exp, runId)
                                                                    .flatMap(run -> this.experimentManagerInputPort.logRunMetric(tenant, project, exp, run, runMetric)
                                                                                            .flatMap(e -> ServerResponse.ok()
                                                                                                    .contentType(Constants.DATA_RUN_METRIC)
                                                                                                    .bodyValue(e)
                                                                                            )

                                                                    )
                                                                    .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                                            .contentType(Constants.DATA_ERROR)
                                                                            .bodyValue(StandardErrorCodes.EXPERIMENT_RUN_NOT_FOUND.getError(runId)))
                                                    )
                                                    .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                            .contentType(Constants.DATA_ERROR)
                                                            .bodyValue(StandardErrorCodes.EXPERIMENT_NOT_FOUND.getError(experimentId)));
                                        }
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId)))
                );
    }

    public Mono<ServerResponse> getExperimentRunParams(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        String experimentId = request.pathVariable("experiment_id");
        String runId = request.pathVariable("run_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        {
                                            Mono<Experiment> experiment;
                                            if("_".equals(experimentId)) {
                                                experiment = this.experimentManagerInputPort.findExperimentByRunId(tenant, project, runId);
                                            } else {
                                                experiment = this.experimentManagerInputPort.findExperimentById(tenant, project, experimentId);
                                            }
                                            return experiment
                                                    .flatMap(exp ->
                                                            this.experimentManagerInputPort.findExperimentRunById(tenant, project, exp, runId)
                                                                    .flatMap(run -> this.experimentManagerInputPort.getRunParams(tenant, project, exp, run)
                                                                            .collectList()
                                                                            .flatMap(e -> ServerResponse.ok()
                                                                                    .contentType(Constants.DATA_RUN_PARAM)
                                                                                    .bodyValue(e)
                                                                            )

                                                                    )
                                                                    .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                                            .contentType(Constants.DATA_ERROR)
                                                                            .bodyValue(StandardErrorCodes.EXPERIMENT_RUN_NOT_FOUND.getError(runId)))
                                                    )
                                                    .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                            .contentType(Constants.DATA_ERROR)
                                                            .bodyValue(StandardErrorCodes.EXPERIMENT_NOT_FOUND.getError(experimentId)));
                                        }
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId)))
                );

    }

    public Mono<ServerResponse> logExperimentRunParam(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        String experimentId = request.pathVariable("experiment_id");
        String runId = request.pathVariable("run_id");
        String key = request.queryParam("key").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("key"));
        String value = request.queryParam("value").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("value"));

        RunParam runParam = new RunParam();
        runParam.setRunId(runId);
        runParam.setKey(key);
        runParam.setValue(value);

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        {
                                            Mono<Experiment> experiment;
                                            if("_".equals(experimentId)) {
                                                experiment = this.experimentManagerInputPort.findExperimentByRunId(tenant, project, runId);
                                            } else {
                                                experiment = this.experimentManagerInputPort.findExperimentById(tenant, project, experimentId);
                                            }
                                            return experiment
                                                    .flatMap(exp ->
                                                            this.experimentManagerInputPort.findExperimentRunById(tenant, project, exp, runId)
                                                                    .flatMap(run -> this.experimentManagerInputPort.logRunParam(tenant, project, exp, run, runParam)
                                                                            .flatMap(e -> ServerResponse.ok()
                                                                                    .contentType(Constants.DATA_RUN_METRIC)
                                                                                    .bodyValue(e)
                                                                            )

                                                                    )
                                                                    .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                                            .contentType(Constants.DATA_ERROR)
                                                                            .bodyValue(StandardErrorCodes.EXPERIMENT_RUN_NOT_FOUND.getError(runId)))
                                                    )
                                                    .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                            .contentType(Constants.DATA_ERROR)
                                                            .bodyValue(StandardErrorCodes.EXPERIMENT_NOT_FOUND.getError(experimentId)));
                                        }
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId)))
                );
    }

    public Mono<ServerResponse> getExperimentRunMetrics(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        String experimentId = request.pathVariable("experiment_id");
        String runId = request.pathVariable("run_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        {
                                            Mono<Experiment> experiment;
                                            if("_".equals(experimentId)) {
                                                experiment = this.experimentManagerInputPort.findExperimentByRunId(tenant, project, runId);
                                            } else {
                                                experiment = this.experimentManagerInputPort.findExperimentById(tenant, project, experimentId);
                                            }
                                            return experiment
                                                    .flatMap(exp ->
                                                            this.experimentManagerInputPort.findExperimentRunById(tenant, project, exp, runId)
                                                                    .flatMap(run -> this.experimentManagerInputPort.getRunMetrics(tenant, project, exp, run)
                                                                                            .collectList()
                                                                                            .flatMap(e -> ServerResponse.ok()
                                                                                                    .contentType(Constants.DATA_RUN_METRIC)
                                                                                                    .bodyValue(e)
                                                                                            )
                                                                                    
                                                                    )
                                                                    .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                                            .contentType(Constants.DATA_ERROR)
                                                                            .bodyValue(StandardErrorCodes.EXPERIMENT_RUN_NOT_FOUND.getError(runId)))
                                                    )
                                                    .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                            .contentType(Constants.DATA_ERROR)
                                                            .bodyValue(StandardErrorCodes.EXPERIMENT_NOT_FOUND.getError(experimentId)));
                                        }
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId)))
                );

    }

    public Mono<ServerResponse> getExperimentMetrics(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        String experimentId = request.pathVariable("experiment_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.projectManagerInputPort.findProjectById(tenant, projectId)
                                .flatMap(project ->
                                        this.experimentManagerInputPort.findExperimentById(tenant, project, experimentId)
                                                .flatMap(experiment ->
                                                        this.experimentManagerInputPort.getExperimentMetrics(tenant, project, experiment)
                                                                .collectList()
                                                                .flatMap(m -> ServerResponse.ok()
                                                                        .contentType(Constants.DATA_RUN_METRIC)
                                                                        .bodyValue(m)))
                                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.EXPERIMENT_NOT_FOUND.getError(experimentId))
                                                )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PROJECT_NOT_FOUND.getError(projectId))
                                )
                );

    }
}

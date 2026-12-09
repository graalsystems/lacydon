package graal.systems.system.storage.job.jdbc;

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

import graal.systems.core.NothingWrittenException;
import graal.systems.system.StandardErrorCodes;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import graal.systems.system.*;
import graal.systems.system.adapter.ExperimentRepositoryAdapter;
import graal.systems.core.Tenant;
import graal.systems.core.json.JsonUtils;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Optional;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcExperimentRepositoryAdapterImpl implements ExperimentRepositoryAdapter {

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    public BiFunction<Row, RowMetadata, Experiment> experimentMapper = (row, meta) -> {
        Experiment experiment = new Experiment();
        experiment.setId(row.get("id", String.class));
        experiment.setProjectId(row.get("project_id", String.class));
        experiment.setUpdated(row.get("updated", Instant.class));
        experiment.setCreated(row.get("created", Instant.class));
        experiment.setName(row.get("name", String.class));
        experiment.setDescription(row.get("description", String.class));
        experiment.setOwner(row.get("owner", String.class));

        experiment.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        experiment.setLabels(JsonUtils.parseJson(getObjectMapper(), row.get("labels", String.class), new TypeReference<>() {
        }));

        return experiment;
    };

    public BiFunction<Row, RowMetadata, ExperimentRun> experimentRunMapper = (row, meta) -> {
        ExperimentRun run = new ExperimentRun();
        run.setId(row.get("id", String.class));
        run.setExperimentId(row.get("experiment_id", String.class));
        run.setProjectId(row.get("project_id", String.class));
        run.setStart(row.get("start", Instant.class));
        run.setUpdate(row.get("update", Instant.class));
        run.setEnd(row.get("end_run", Instant.class));
        run.setName(row.get("name", String.class));
        run.setDescription(row.get("description", String.class));
        run.setArtifactUri(row.get("artifact_uri", String.class));
        run.setStatus(row.get("status", String.class));
        run.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        run.setLabels(JsonUtils.parseJson(getObjectMapper(), row.get("labels", String.class), new TypeReference<>() {
        }));

        return run;
    };

    public BiFunction<Row, RowMetadata, Long> totalMapper = (row, meta) -> {
        return row.get("total", Long.class);
    };
    public BiFunction<Row, RowMetadata, RunMetric> metricMapper = (row, meta) -> {
        RunMetric metric = new RunMetric();
        metric.setRunId(row.get("run_id", String.class));
        metric.setKey(row.get("key", String.class));
        metric.setValue(row.get("value", Double.class));
        metric.setStep(row.get("step", Long.class));
        metric.setTimestamp(row.get("timestamp", Long.class));
        return metric;
    };
    public BiFunction<Row, RowMetadata, RunParam> paramMapper = (row, meta) -> {
        RunParam param = new RunParam();
        param.setRunId(row.get("run_id", String.class));
        param.setKey(row.get("key", String.class));
        param.setValue(row.get("value", String.class));
        return param;
    };

    @Override
    public Mono<Experiment> updateExperiment(Tenant tenant, Project project, Experiment experiment) {
        return this.databaseClient
                .sql("""
                        update s_system.experiment set 
                        name = :name,
                        description = :description, 
                        metadata = :metadata,
                        updated = :updated
                        where tenant_id = :tenant_id and project_id = :project_id and id = :id
                        """)
                .bind("name", fromOrEmpty(experiment.getName(), String.class))
                .bind("description", fromOrEmpty(experiment.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, experiment.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("updated", experiment.getUpdated())
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId())
                .bind("id", experiment.getId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne écrite = la ressource n'est plus là (ou hors périmètre) → 404, pas 200.
                .flatMap(NothingWrittenException.atLeastOne(experiment, () -> StandardErrorCodes.EXPERIMENT_NOT_FOUND.getError(experiment.getId())))
                ;
    }

    @Override
    public Mono<Experiment> createExperiment(Tenant tenant, Project project, Experiment experiment) {
        return this.databaseClient
                .sql("""
                        insert into s_system.experiment (
                            id, 
                            tenant_id, 
                            project_id, 
                            created, 
                            name, 
                            description, 
                            owner, 
                            updated,
                            labels,
                            metadata
                        ) values (
                            :id, 
                            :tenant_id, 
                            :project_id, 
                            :created, 
                            :name, 
                            :description, 
                            :owner,  
                            :updated,
                            :labels,
                            :metadata
                        )
                        """)
                .bind("id", experiment.getId())
                .bind("tenant_id", tenant.getId())
                .bind("created", experiment.getCreated())
                .bind("name", experiment.getName())
                .bind("description", fromOrEmpty(experiment.getDescription(), String.class))
                .bind("owner", experiment.getOwner())
                .bind("project_id", project.getId())
                .bind("updated", experiment.getUpdated())
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, experiment.getLabels(), new TypeReference<>() {
                }), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, experiment.getMetadata(), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(experiment);
    }

    @Override
    public Mono<Void> deleteExperiment(Tenant tenant, Project project, Experiment experiment) {
        return this.databaseClient
                .sql("delete from s_system.experiment where tenant_id = :tenant_id and project_id = :project_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId())
                .bind("id", experiment.getId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne supprimée = rien n'a eu lieu → 404, pas 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.EXPERIMENT_NOT_FOUND.getError(experiment.getId())));
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Page<Experiment>> findExperiments(Tenant tenant, Project project, Pageable pageable, Optional<String> name) {
        // Filtres LIÉS, jamais concaténés dans le SQL (injection SQL relevée le 2026-10-06).
        java.util.Map<String, Object> filtres = new java.util.HashMap<>();
        String resultsSql = "select * from s_system.experiment where tenant_id = :tenant_id and project_id = :project_id";
        String countSql = "select count(*) as total from s_system.experiment where tenant_id = :tenant_id and project_id = :project_id";
        if (name.isPresent()) {
            resultsSql += " and name = :f_name";
            filtres.put("f_name", name.get());
            countSql += " and name = :f_name";
        }
        resultsSql += " limit :limit offset :offset";
        return Mono.zip(
                        this.databaseClient
                                .sql(resultsSql)
                                .bindValues(filtres)
                                .bind("tenant_id", tenant.getId())
                                .bind("project_id", project.getId())
                                .bind("limit", pageable.getPageSize())
                                .bind("offset", pageable.getOffset())
                                .map(this.experimentMapper)
                                .all()
                                .collectList(),
                        this.databaseClient
                                .sql(countSql)
                                .bindValues(filtres)
                                .bind("tenant_id", tenant.getId())
                                .bind("project_id", project.getId())
                                .map(this.totalMapper)
                                .one()
                )
                .map(r -> new PageImpl<>(r.getT1(), pageable, r.getT2()));
    }

    @Override
    public Flux<Experiment> findAllExperiments(Tenant tenant) {
        String resultsSql = "select * from s_system.experiment where tenant_id = :tenant_id";
        return this.databaseClient
                .sql(resultsSql)
                .bind("tenant_id", tenant.getId())
                .map(this.experimentMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Experiment> findExperimentById(Tenant tenant, Project project, String id) {
        return this.databaseClient
                .sql("select * from s_system.experiment where tenant_id = :tenant_id and project_id = :project_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId())
                .bind("id", id)
                .map(this.experimentMapper)
                .one();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Experiment> findExperimentById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_system.experiment where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.experimentMapper)
                .one();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<ExperimentRun> findExperimentRunById(Tenant tenant, Project project, Experiment experiment, String id) {
        return this.databaseClient
                .sql("select * from s_system.experiment_run where tenant_id = :tenant_id and project_id = :project_id and experiment_id = :experiment_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId())
                .bind("experiment_id", experiment.getId())
                .bind("id", id)
                .map(this.experimentRunMapper)
                .one();
    }


    @Override
    public Mono<Void> deleteExperimentRunById(Tenant tenant, Project project, Experiment experiment, String id) {
        return this.databaseClient
                .sql("delete from s_system.experiment_run where tenant_id = :tenant_id and project_id = :project_id and experiment_id = :experiment_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId())
                .bind("experiment_id", experiment.getId())
                .bind("id", id)
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne supprimée = rien n'a eu lieu → 404, pas 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.EXPERIMENT_RUN_NOT_FOUND.getError(id)));
    }


    @Override
    public Mono<ExperimentRun> createRunForExperiment(Tenant tenant, Project project, Experiment experiment, ExperimentRun run) {
        return this.databaseClient
                .sql("""
                        insert into s_system.experiment_run (
                            id, 
                            name,
                            tenant_id, 
                            project_id,
                            experiment_id, 
                            artifact_uri,
                            status,
                            description, 
                            start, 
                            update,
                            end_run,
                            labels,
                            metadata
                        ) values (
                            :id, 
                            :name,
                            :tenant_id, 
                            :project_id, 
                            :experiment_id,
                            :artifact_uri,
                            :status, 
                            :description, 
                            :start,  
                            :update,
                            :end_run,
                            :labels,
                            :metadata
                        )
                        """)
                .bind("id", run.getId())
                .bind("tenant_id", tenant.getId())
                .bind("start", run.getStart())
                .bind("experiment_id", experiment.getId())
                .bind("artifact_uri", run.getArtifactUri())
                .bind("status", run.getStatus())
                .bind("name", run.getName())
                .bind("description", fromOrEmpty(run.getDescription(), String.class))
                .bind("project_id", project.getId())
                .bind("update", run.getUpdate())
                .bind("end_run", fromOrEmpty(run.getEnd(), Instant.class))
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, experiment.getLabels(), new TypeReference<>() {
                }), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, run.getMetadata(), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(run);
    }


    @Override
    public Mono<ExperimentRun> updateExperimentRun(Tenant tenant, Project project, ExperimentRun run) {
        return this.databaseClient
                .sql("""
                        update s_system.experiment_run set 
                        name = :name,
                        description = :description, 
                        metadata = :metadata,
                        update = :update,
                        status = :status,
                        end_run = :end_run
                        where tenant_id = :tenant_id and project_id = :project_id and id = :id
                        """)
                .bind("name", fromOrEmpty(run.getName(), String.class))
                .bind("description", fromOrEmpty(run.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, run.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("update", run.getUpdate())
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId())
                .bind("id", run.getId())
                .bind("status", fromOrEmpty(run.getStatus(), String.class))
                .bind("end_run", fromOrEmpty(run.getEnd(), Instant.class))
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne écrite = la ressource n'est plus là (ou hors périmètre) → 404, pas 200.
                .flatMap(NothingWrittenException.atLeastOne(run, () -> StandardErrorCodes.EXPERIMENT_RUN_NOT_FOUND.getError(run.getId())))
                ;
    }

    @Override
    public Mono<Experiment> findExperimentByRunId(Tenant tenant, Project project, String runId) {
        return this.databaseClient
                .sql("""
                        select * from s_system.experiment
                        left join s_system.experiment_run on s_system.experiment.id=s_system.experiment_run.experiment_id and s_system.experiment.tenant_id=s_system.experiment_run.tenant_id and s_system.experiment.project_id=s_system.experiment_run.project_id
                        where s_system.experiment.tenant_id=:tenant_id and s_system.experiment.project_id=:project_id and s_system.experiment_run.id=:id
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId())
                .bind("id", runId)
                .map(this.experimentMapper)
                .one();
    }

    @Override
    public Mono<Page<ExperimentRun>> findRunsForExperiment(Tenant tenant, Project project, Experiment experiment, Pageable pageable) {
        String resultsSql = "select * from s_system.experiment_run where tenant_id = :tenant_id and project_id = :project_id and experiment_id = :experiment_id limit :limit offset :offset";
        String countSql = "select count(*) as total from s_system.experiment_run where tenant_id = :tenant_id and project_id = :project_id and experiment_id = :experiment_id";
        return Mono.zip(
                        this.databaseClient
                                .sql(resultsSql)
                                .bind("tenant_id", tenant.getId())
                                .bind("project_id", project.getId())
                                .bind("experiment_id", experiment.getId())
                                .bind("limit", pageable.getPageSize())
                                .bind("offset", pageable.getOffset())
                                .map(this.experimentRunMapper)
                                .all()
                                .collectList(),
                        this.databaseClient
                                .sql(countSql)
                                .bind("tenant_id", tenant.getId())
                                .bind("project_id", project.getId())
                                .bind("experiment_id", experiment.getId())
                                .map(this.totalMapper)
                                .one()
                )
                .map(r -> new PageImpl<>(r.getT1(), pageable, r.getT2()));
    }

    @Override
    public Mono<RunMetric> logRunMetric(Tenant tenant, Project project, Experiment experiment, ExperimentRun run, RunMetric runMetric) {
        return this.databaseClient
                .sql("""
                        insert into s_system.metric(
                            tenant_id,
                            project_id,
                            experiment_id,
                            run_id,
                            key,
                            value,
                            step,
                            timestamp
                        ) values (
                            :tenant_id,
                            :project_id,
                            :experiment_id,
                            :run_id,
                            :key,
                            :value,
                            :step,
                            :timestamp
                        )
                        on conflict on constraint unique_run_metric
                        do
                        update set value = :value, timestamp = :timestamp
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId())
                .bind("experiment_id", experiment.getId())
                .bind("run_id", run.getId())
                .bind("key", runMetric.getKey())
                .bind("value", runMetric.getValue())
                .bind("step", runMetric.getStep())
                .bind("timestamp", runMetric.getTimestamp())
                .then()
                .thenReturn(runMetric);
    }

    @Override
    public Flux<RunMetric> getRunMetrics(Tenant tenant, Project project, Experiment exp, ExperimentRun run) {
        String resultsSql = "select * from s_system.metric where tenant_id = :tenant_id and project_id = :project_id and experiment_id = :experiment_id and run_id = :run_id";
        return this.databaseClient
                .sql(resultsSql)
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId())
                .bind("experiment_id", exp.getId())
                .bind("run_id", run.getId())
                .map(this.metricMapper)
                .all();
    }

    @Override
    public Flux<RunMetric> getExperimentMetrics(Tenant tenant, Project project, Experiment exp) {
        String resultsSql = "select * from s_system.metric where tenant_id = :tenant_id and project_id = :project_id and experiment_id = :experiment_id";
        return this.databaseClient
                .sql(resultsSql)
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId())
                .bind("experiment_id", exp.getId())
                .map(this.metricMapper)
                .all();
    }

    @Override
    public Flux<RunParam> getRunParams(Tenant tenant, Project project, Experiment exp, ExperimentRun run) {
        String resultsSql = "select * from s_system.param where tenant_id = :tenant_id and project_id = :project_id and experiment_id = :experiment_id and run_id = :run_id";
        return this.databaseClient
                .sql(resultsSql)
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId())
                .bind("experiment_id", exp.getId())
                .bind("run_id", run.getId())
                .map(this.paramMapper)
                .all();
    }

    @Override
    public Mono<RunParam> logRunParam(Tenant tenant, Project project, Experiment experiment, ExperimentRun run, RunParam runParam) {
        return this.databaseClient
                .sql("""
                        insert into s_system.param(
                            tenant_id,
                            project_id,
                            experiment_id,
                            run_id,
                            key,
                            value,
                            step,
                            timestamp
                        ) values (
                            :tenant_id,
                            :project_id,
                            :experiment_id,
                            :run_id,
                            :key,
                            :value,
                            :step,
                            :timestamp
                        )
                        on conflict on constraint unique_run_param
                        do
                        update set value = :value, timestamp = :timestamp
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId())
                .bind("experiment_id", experiment.getId())
                .bind("run_id", run.getId())
                .bind("key", runParam.getKey())
                .bind("value", runParam.getValue())
                .then()
                .thenReturn(runParam);
    }
}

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
import graal.systems.system.Project;
import graal.systems.system.RunStats;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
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
import org.springframework.util.CollectionUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuples;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcWorkflowRepositoryAdapterImpl implements WorkflowRepositoryAdapter {

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    public final BiFunction<Row, RowMetadata, WorkflowRun> runMapper = (row, meta) -> {
        WorkflowRun workflowRun = new WorkflowRun();
        workflowRun.setId(row.get("id", String.class));
        workflowRun.setWorkflowId(row.get("workflow_id", String.class));
        workflowRun.setProjectId(row.get("project_id", String.class));
        workflowRun.setInfrastructureId(row.get("infrastructure_id", String.class));
        workflowRun.setName(row.get("name", String.class));
        workflowRun.setStatus(row.get("status", String.class));
        workflowRun.setParameters(JsonUtils.parseJson(getObjectMapper(), row.get("parameters", String.class), new TypeReference<>() {
        }));
        workflowRun.setUpdated(row.get("updated", Instant.class));
        workflowRun.setCreated(row.get("created", Instant.class));
        workflowRun.setDescription(row.get("description", String.class));
        workflowRun.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        workflowRun.setOwner(row.get("owner", String.class));
        return workflowRun;
    };

    public BiFunction<Row, RowMetadata, Workflow> workflowMapper = (row, meta) -> {
        Workflow workflow = new Workflow();
        workflow.setId(row.get("id", String.class));
        workflow.setProjectId(row.get("project_id", String.class));
        workflow.setIdentityId(row.get("identity_id", String.class));
        workflow.setName(row.get("name", String.class));
        workflow.setParameters(JsonUtils.parseJson(getObjectMapper(), row.get("parameters", String.class), new TypeReference<>() {
        }));
        workflow.setUpdated(row.get("updated", Instant.class));
        workflow.setCreated(row.get("created", Instant.class));
        workflow.setDescription(row.get("description", String.class));
        workflow.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        workflow.setLabels(JsonUtils.parseJson(getObjectMapper(), row.get("labels", String.class), new TypeReference<>() {
        }));
        workflow.setTasks(JsonUtils.parseJson(getObjectMapper(), row.get("tasks", String.class), new TypeReference<>() {
        }));
        workflow.setNotifications(JsonUtils.parseJson(getObjectMapper(), row.get("notifications", String.class), new TypeReference<>() {
        }));
        workflow.setSla(JsonUtils.parseJson(getObjectMapper(), row.get("sla", String.class), new TypeReference<>() {
        }));
        workflow.setSchedule(JsonUtils.parseJson(getObjectMapper(), row.get("schedule", String.class), new TypeReference<>() {
        }));
        workflow.setOwner(row.get("owner", String.class));
        workflow.setMaxActiveRuns(row.get("max_active_runs", Integer.class));
        workflow.setMaxParallelTasks(row.get("max_parallel_tasks", Integer.class));
        workflow.setFailurePolicy(row.get("failure_policy", String.class));
        workflow.setInputs(JsonUtils.parseJson(getObjectMapper(), row.get("inputs", String.class), new TypeReference<>() {
        }));
        return workflow;
    };

    public BiFunction<Row, RowMetadata, Long> totalMapper = (row, meta) -> row.get("total", Long.class);

    @Override
    public Mono<RunStats> getStatsByProject(Tenant tenant, Project project) {
        String sql = "select status, count(*) as result from s_system.workflow_run as run left join s_system.workflow on workflow.id = workflow_id where run.tenant_id = :tenant_id and run.project_id = :project_id group by status";
        DatabaseClient.GenericExecuteSpec spec = this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId());
        return getStatsFromSpec(spec);
    }

    @Override
    public Mono<RunStats> getStatsByWorkflowId(Tenant tenant, String workflowId) {
        String sql = "select status, count(*) as result from s_system.workflow_run where tenant_id = :tenant_id and workflow_id = :workflow_id group by status";
        DatabaseClient.GenericExecuteSpec spec = this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .bind("workflow_id", workflowId);
        return getStatsFromSpec(spec);
    }

    private Mono<RunStats> getStatsFromSpec(DatabaseClient.GenericExecuteSpec spec) {
        return spec
                .map(r -> Tuples.of(r.get("status", String.class), r.get("result", Long.class)))
                .all()
                .collectList()
                .map(l -> {
                    Map<String, Long> resultByStatus = l.stream()
                            .collect(Collectors.toMap(
                                    r -> r.getT1(),
                                    r -> r.getT2()
                            ));
                    long completedRuns = resultByStatus.getOrDefault("complete", 0L);
                    long failedRuns = resultByStatus.getOrDefault("failed", 0L);
                    long unknownRuns = resultByStatus.getOrDefault("unknown", 0L);
                    long runningRuns = resultByStatus.getOrDefault("running", 0L);
                    return new RunStats(completedRuns + failedRuns + unknownRuns + runningRuns, completedRuns, failedRuns, unknownRuns, runningRuns);
                });
    }

    @Override
    public Flux<Workflow> findWorkflowsByIds(Tenant tenant, List<String> ids) {
        if (CollectionUtils.isEmpty(ids)) {
            return Flux.empty();
        }
        return this.databaseClient
                .sql("select * from s_system.workflow where tenant_id = :tenant_id and id in (:ids)")
                .bind("tenant_id", tenant.getId())
                .bind("ids", ids)
                .map(this.workflowMapper)
                .all();
    }

    @Override
    public Mono<Page<Workflow>> findWorkflowsByProject(Tenant tenant, Project project, Pageable pageable) {
        String resultsSql = "select * from s_system.workflow where tenant_id = :tenant_id and project_id = :project_id";
        String countSql = "select count(*) as total from s_system.workflow where tenant_id = :tenant_id and project_id = :project_id";

        resultsSql += " order by created desc";
        resultsSql += " limit :limit offset :offset";

        return Mono.zip(
                        this.databaseClient
                                .sql(resultsSql)
                                .bind("tenant_id", tenant.getId())
                                .bind("project_id", project.getId())
                                .bind("limit", pageable.getPageSize())
                                .bind("offset", pageable.getOffset())
                                .map(this.workflowMapper)
                                .all()
                                .collectList(),
                        this.databaseClient
                                .sql(countSql)
                                .bind("tenant_id", tenant.getId())
                                .bind("project_id", project.getId())
                                .map(this.totalMapper)
                                .one()
                )
                .map(r -> new PageImpl<>(r.getT1(), pageable, r.getT2())); // TODO
    }

    @Override
    public Mono<WorkflowRun> createRunForWorkflow(Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        workflowRun.setId(UUID.randomUUID().toString());
        workflowRun.setWorkflowId(workflow.getId());
        workflowRun.setProjectId(workflow.getProjectId());
        return this.databaseClient
                .sql("""
                        insert into s_system.workflow_run (
                            id, 
                            tenant_id, 
                            project_id, 
                            workflow_id,
                            infrastructure_id,
                            created,
                            description, 
                            metadata,
                            name,
                            owner,
                            status,
                            parameters,
                            updated
                        ) values (
                            :id,
                            :tenant_id,
                            :project_id,
                            :workflow_id, 
                            :infrastructure_id, 
                            :created,
                            :description, 
                            :metadata,
                            :name,
                            :owner,
                            :status,
                            :parameters,
                            :updated
                        )
                        """)
                .bind("id", workflowRun.getId())
                .bind("tenant_id", tenant.getId())
                .bind("project_id", workflowRun.getProjectId())
                .bind("workflow_id", workflowRun.getWorkflowId())
                .bind("infrastructure_id", workflowRun.getInfrastructureId())
                .bind("created", workflowRun.getCreated())
                .bind("description", fromOrEmpty(workflowRun.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, workflowRun.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("name", workflowRun.getName())
                .bind("owner", fromOrEmpty(workflowRun.getOwner(), String.class))
                .bind("status", workflowRun.getStatus())
                .bind("parameters", fromOrEmpty(JsonUtils.toJson(this.objectMapper, workflowRun.getParameters(), new TypeReference<>() {
                }), String.class))
                .bind("updated", workflowRun.getUpdated())
                .then()
                .thenReturn(workflowRun)
                ;
    }

    @Override
    public Mono<WorkflowRun> updateRun(Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        // Écriture de l'ordonnanceur (watcher d'événements, lancement) : zéro ligne n'y est pas une
        // erreur — la couper interromprait l'usage facturé qui suit (dette 29, 2026-10-06).
        return runUpdate(tenant, workflow, workflowRun)
                .then()
                .thenReturn(workflowRun);
    }

    @Override
    public Mono<WorkflowRun> updateExistingRun(Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        // PATCH de l'API : la ligne lue par le handler a pu disparaître avant l'écriture (DELETE
        // concurrent) ; zéro ligne = 404 RUN_NOT_FOUND, plus un 200 sur un run qui n'existe plus.
        return runUpdate(tenant, workflow, workflowRun)
                .fetch().rowsUpdated()
                .flatMap(NothingWrittenException.atLeastOne(workflowRun, () -> StandardErrorCodes.RUN_NOT_FOUND.getError(workflowRun.getId(), workflow.getId())));
    }

    private org.springframework.r2dbc.core.DatabaseClient.GenericExecuteSpec runUpdate(Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        return this.databaseClient
                .sql("""
                        update s_system.workflow_run set 
                        name = :name,
                        status = :status,
                        description = :description, 
                        metadata = :metadata,
                        parameters = :parameters,
                        updated = :updated
                        where tenant_id = :tenant_id and workflow_id = :workflow_id and id = :id
                        """)
                .bind("description", fromOrEmpty(workflowRun.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, workflowRun.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("name", workflowRun.getName())
                .bind("status", workflowRun.getStatus())
                .bind("parameters", fromOrEmpty(JsonUtils.toJson(this.objectMapper, workflowRun.getParameters(), new TypeReference<>() {
                }), String.class))
                .bind("updated", workflowRun.getUpdated())
                .bind("tenant_id", tenant.getId())
                .bind("workflow_id", workflow.getId())
                .bind("id", workflowRun.getId());
    }

    @Override
    public Mono<Workflow> updateWorkflow(Tenant tenant, Workflow workflow) {
        return this.databaseClient
                .sql("""
                        update s_system.workflow set 
                        description = :description, 
                        metadata = :metadata,
                        labels = :labels,
                        tasks = :tasks,
                        name = :name,
                        notifications = :notifications,
                        sla = :sla,
                        parameters = :parameters,
                        schedule = :schedule,
                        max_active_runs = :max_active_runs,
                        max_parallel_tasks = :max_parallel_tasks,
                        failure_policy = :failure_policy,
                        inputs = :inputs,
                        updated = :updated
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("id", workflow.getId())
                .bind("tenant_id", tenant.getId())
                .bind("description", fromOrEmpty(workflow.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, workflow.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, workflow.getLabels(), new TypeReference<>() {
                }), String.class))
                .bind("tasks", fromOrEmpty(JsonUtils.toJson(this.objectMapper, workflow.getTasks(), new TypeReference<>() {
                }), String.class))
                .bind("name", workflow.getName())
                .bind("notifications", fromOrEmpty(JsonUtils.toJson(this.objectMapper, workflow.getNotifications(), new TypeReference<>() {
                }), String.class))
                .bind("sla", fromOrEmpty(JsonUtils.toJson(this.objectMapper, workflow.getSla(), new TypeReference<>() {
                }), String.class))
                .bind("parameters", fromOrEmpty(JsonUtils.toJson(this.objectMapper, workflow.getParameters(), new TypeReference<>() {
                }), String.class))
                // `schedule` est facultatif au contrat et la colonne admet NULL : `bind(nom, null)` levait
                // « must not be null », donc 500 sur tout workflow sans planification (2026-10-03).
                .bind("schedule", fromOrEmpty(JsonUtils.toJson(this.objectMapper, workflow.getSchedule(), new TypeReference<>() {
                }), String.class))
                .bind("max_active_runs", fromOrEmpty(workflow.getMaxActiveRuns(), Integer.class))
                .bind("max_parallel_tasks", fromOrEmpty(workflow.getMaxParallelTasks(), Integer.class))
                .bind("failure_policy", fromOrEmpty(workflow.getFailurePolicy(), String.class))
                .bind("inputs", fromOrEmpty(workflow.getInputs() == null || workflow.getInputs().isEmpty() ? null
                        : JsonUtils.toJson(this.objectMapper, workflow.getInputs(), new TypeReference<>() {
                }), String.class))
                .bind("updated", workflow.getUpdated())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne écrite = la ressource n'est plus là (ou hors périmètre) → 404, pas 200.
                .flatMap(NothingWrittenException.atLeastOne(workflow, () -> StandardErrorCodes.WORKFLOW_NOT_FOUND.getError(workflow.getId())))
                ;
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<WorkflowRun> findRunsByWorkflowId(Tenant tenant, Workflow workflow) {
        return this.databaseClient
                .sql("select * from s_system.workflow_run where tenant_id = :tenant_id and workflow_id = :workflow_id order by created desc")
                .bind("tenant_id", tenant.getId())
                .bind("workflow_id", workflow.getId())
                .map(this.runMapper)
                .all();
    }

    @Transactional
    @Override
    public Mono<Void> lockRunAdmission(Tenant tenant, String workflowId) {
        // Verrou consultatif de transaction : relâché au COMMIT/ROLLBACK de la transaction du lancement, donc
        // APRÈS l'insertion du run. Le suivant lit alors le compte à jour (READ COMMITTED : un instantané par requête).
        return this.databaseClient
                .sql("select pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .bind("key", "workflow-run-admission/" + tenant.getId() + "/" + workflowId)
                .map((row, meta) -> 1)
                .one()
                .then();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Long> countActiveRuns(Tenant tenant, String workflowId) {
        // Lot L2 (2026-10-21) : « actif » = pas terminé ; `unknown` est le court instant entre l'insertion et le
        // passage en `running` du lancement.
        return this.databaseClient
                .sql("select count(*) as n from s_system.workflow_run where tenant_id = :tenant_id and workflow_id = :workflow_id and status in ('unknown', 'running')")
                .bind("tenant_id", tenant.getId())
                .bind("workflow_id", workflowId)
                .map((row, meta) -> row.get("n", Long.class))
                .one()
                .defaultIfEmpty(0L);
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<WorkflowRun> findRunByWorkflowIdAndRunId(Tenant tenant, String workflowId, String runId) {
        return this.databaseClient
                .sql("select * from s_system.workflow_run where tenant_id = :tenant_id and workflow_id = :workflow_id and id = :run_id")
                .bind("tenant_id", tenant.getId())
                .bind("workflow_id", workflowId)
                .bind("run_id", runId)
                .map(this.runMapper)
                .one();
    }

    @Override
    public Mono<Void> deleteRunForWorkflow(Tenant tenant, Workflow workflow, WorkflowRun workflowRun) {
        return this.databaseClient
                .sql("delete from s_system.workflow_run where tenant_id = :tenant_id and workflow_id = :workflow_id and id = :run_id")
                .bind("tenant_id", tenant.getId())
                .bind("workflow_id", workflow.getId())
                .bind("run_id", workflowRun.getId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne supprimée = rien n'a eu lieu → 404, pas 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.RUN_NOT_FOUND.getError(workflowRun.getId(), workflow.getId())));
    }

    @Override
    public Mono<Void> deleteRunForWorkflow(Tenant tenant, Workflow workflow) {
        return this.databaseClient
                .sql("delete from s_system.workflow_run where tenant_id = :tenant_id and workflow_id = :workflow_id")
                .bind("tenant_id", tenant.getId())
                .bind("workflow_id", workflow.getId())
                .then();
    }

    @Override
    public Mono<Workflow> createWorkflow(Tenant tenant, Project project, Workflow workflow) {
        return this.databaseClient
                .sql("""
                        insert into s_system.workflow (
                            id, 
                            tenant_id, 
                            project_id, 
                            identity_id, 
                            created,
                            description, 
                            metadata,
                            labels,
                            tasks,
                            name,
                            owner,
                            notifications,
                            sla,
                            parameters,
                            schedule,
                            max_active_runs,
                            max_parallel_tasks,
                            failure_policy,
                            inputs,
                            updated
                        ) values (
                            :id, 
                            :tenant_id,
                            :project_id,
                            :identity_id,
                            :created, 
                            :description, 
                            :metadata,
                            :labels,
                            :tasks,
                            :name,
                            :owner,
                            :notifications,
                            :sla,
                            :parameters,
                            :schedule,
                            :max_active_runs,
                            :max_parallel_tasks,
                            :failure_policy,
                            :inputs,
                            :updated
                        )
                        """)
                .bind("id", workflow.getId())
                .bind("tenant_id", tenant.getId())
                .bind("project_id", workflow.getProjectId())
                .bind("identity_id", fromOrEmpty(workflow.getIdentityId(), String.class))
                .bind("created", workflow.getCreated())
                .bind("description", fromOrEmpty(workflow.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, workflow.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, workflow.getLabels(), new TypeReference<>() {
                }), String.class))
                .bind("tasks", fromOrEmpty(JsonUtils.toJson(this.objectMapper, workflow.getTasks(), new TypeReference<>() {
                }), String.class))
                .bind("name", workflow.getName())
                .bind("owner", fromOrEmpty(workflow.getOwner(), String.class))
                .bind("notifications", fromOrEmpty(JsonUtils.toJson(this.objectMapper, workflow.getNotifications(), new TypeReference<>() {
                }), String.class))
                .bind("sla", fromOrEmpty(JsonUtils.toJson(this.objectMapper, workflow.getSla(), new TypeReference<>() {
                }), String.class))
                .bind("parameters", fromOrEmpty(JsonUtils.toJson(this.objectMapper, workflow.getParameters(), new TypeReference<>() {
                }), String.class))
                // `schedule` est facultatif au contrat et la colonne admet NULL : `bind(nom, null)` levait
                // « must not be null », donc 500 sur tout workflow sans planification (2026-10-03).
                .bind("schedule", fromOrEmpty(JsonUtils.toJson(this.objectMapper, workflow.getSchedule(), new TypeReference<>() {
                }), String.class))
                .bind("max_active_runs", fromOrEmpty(workflow.getMaxActiveRuns(), Integer.class))
                .bind("max_parallel_tasks", fromOrEmpty(workflow.getMaxParallelTasks(), Integer.class))
                .bind("failure_policy", fromOrEmpty(workflow.getFailurePolicy(), String.class))
                .bind("inputs", fromOrEmpty(workflow.getInputs() == null || workflow.getInputs().isEmpty() ? null
                        : JsonUtils.toJson(this.objectMapper, workflow.getInputs(), new TypeReference<>() {
                }), String.class))
                .bind("updated", workflow.getUpdated())
                .then()
                .thenReturn(workflow);
    }

    @Override
    public Mono<Void> deleteWorkflowForProject(Tenant tenant, Project project) {
        return this.databaseClient
                .sql("delete from s_system.workflow where tenant_id = :tenant_id and project_id = :project_id")
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId())
                .then();
    }

    @Override
    public Mono<Void> deleteWorkflow(Tenant tenant, Workflow workflow) {
        return this.databaseClient
                .sql("delete from s_system.workflow where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", workflow.getId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne supprimée = rien n'a eu lieu → 404, pas 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.WORKFLOW_NOT_FOUND.getError(workflow.getId())));
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Page<Workflow>> findWorkflows(Tenant tenant, Pageable pageable) {
        String sql = "select * from s_system.workflow where tenant_id = :tenant_id limit :limit offset :offset";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .bind("limit", pageable.getPageSize())
                .bind("offset", pageable.getOffset())
                .map(this.workflowMapper)
                .all()
                .collectList()
                .map(r -> new PageImpl<>(r, pageable, 0)); // TODO
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Workflow> findWorkflowsByProjectAndName(Tenant tenant, String projectId, String name) {
        return this.databaseClient
                .sql("select * from s_system.workflow where tenant_id = :tenant_id and project_id = :project_id and name = :name")
                .bind("tenant_id", tenant.getId())
                .bind("project_id", projectId)
                .bind("name", name)
                .map(this.workflowMapper)
                .all();
    }

    @Override
    public Flux<Workflow> findAllWorkflows(Tenant tenant) {
        String sql = "select * from s_system.workflow where tenant_id = :tenant_id";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .map(this.workflowMapper)
                .all();
    }

    @Transactional(readOnly = true)
    public Mono<Workflow> findWorkflowById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_system.workflow where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.workflowMapper)
                .one();
    }
}

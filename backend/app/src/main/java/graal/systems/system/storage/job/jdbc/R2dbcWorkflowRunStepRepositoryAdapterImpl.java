// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.storage.job.jdbc;

import graal.systems.system.RunningWorkflowRun;
import graal.systems.system.WorkflowRunStep;
import graal.systems.system.adapter.WorkflowRunStepRepositoryAdapter;
import io.r2dbc.spi.Row;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/**
 * {@code s_system.workflow_run_step} (changelog {@code job-updates-1.18-workflow-steps}) et le statut
 * de {@code s_system.workflow_run}. Les dates de la table des étapes sont des {@code timestamptz} liés
 * en {@code OffsetDateTime} UTC (un {@code Instant} nu est interprété dans le fuseau de la session) ;
 * celles de {@code workflow_run} restent des {@code timestamp} relus par le codec {@code Instant}
 * (dette 9), comme {@link R2dbcWorkflowRepositoryAdapterImpl}.
 */
@Service
public class R2dbcWorkflowRunStepRepositoryAdapterImpl implements WorkflowRunStepRepositoryAdapter {

    private final DatabaseClient databaseClient;

    @Autowired
    public R2dbcWorkflowRunStepRepositoryAdapterImpl(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(Row row, String column) {
        OffsetDateTime value = row.get(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static final tools.jackson.databind.json.JsonMapper JSON = tools.jackson.databind.json.JsonMapper.builder().build();
    private static final tools.jackson.core.type.TypeReference<java.util.Map<String, Object>> MAP = new tools.jackson.core.type.TypeReference<>() {
    };

    static java.util.Map<String, Object> read(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JSON.readValue(json, MAP);
        } catch (RuntimeException e) {
            return java.util.Map.of("unreadable", true);
        }
    }

    static String write(java.util.Map<String, Object> value) {
        return value == null ? null : JSON.writeValueAsString(value);
    }

    private static WorkflowRunStep step(Row row) {
        Integer attempt = row.get("attempt", Integer.class);
        return new WorkflowRunStep(row.get("workflow_run_id", String.class), row.get("tenant_id", String.class),
                row.get("task_name", String.class), attempt == null ? 1 : attempt,
                row.get("job_id", String.class), row.get("job_run_id", String.class),
                row.get("status", String.class), row.get("error", String.class),
                instant(row, "created"), instant(row, "updated"),
                read(row.get("outputs", String.class)), row.get("progress", String.class),
                read(row.get("state", String.class)), instant(row, "next_poll_at"), instant(row, "lease_until"),
                row.get("lock_name", String.class));
    }

    @Override
    public Flux<RunningWorkflowRun> findRunning(int limit) {
        return this.databaseClient.sql("select id, tenant_id, workflow_id, infrastructure_id, created"
                        + " from s_system.workflow_run where status = 'running' order by created limit :limit")
                .bind("limit", limit)
                .map((row, meta) -> new RunningWorkflowRun(row.get("tenant_id", String.class),
                        row.get("workflow_id", String.class), row.get("id", String.class),
                        row.get("infrastructure_id", String.class), row.get("created", Instant.class)))
                .all();
    }

    @Override
    public Flux<WorkflowRunStep> findSteps(String workflowRunId) {
        return this.databaseClient.sql("select * from s_system.workflow_run_step where workflow_run_id = :id"
                        + " order by task_name, attempt")
                .bind("id", workflowRunId)
                .map((row, meta) -> step(row))
                .all();
    }

    @Override
    public Mono<Boolean> reserve(WorkflowRunStep step) {
        return this.databaseClient.sql("insert into s_system.workflow_run_step (workflow_run_id, tenant_id, task_name,"
                        + " attempt, job_id, job_run_id, status, error, created, updated, outputs, progress, state, next_poll_at,"
                        + " lock_name)"
                        + " values (:workflow_run_id, :tenant_id, :task_name, :attempt, :job_id, :job_run_id, :status, :error,"
                        + " :created, :created, :outputs, :progress, :state, :next_poll_at, :lock_name)"
                        + " on conflict (workflow_run_id, task_name, attempt) do nothing")
                .bind("workflow_run_id", step.workflowRunId())
                .bind("tenant_id", step.tenantId())
                .bind("task_name", step.taskName())
                .bind("attempt", step.attempt())
                .bind("job_id", fromOrEmpty(step.jobId(), String.class))
                .bind("status", step.status())
                // Une étape terminée dès sa réservation (ErrorTask, condition qui échoue) porte sa raison (2026-10-19).
                .bind("error", fromOrEmpty(step.error(), String.class))
                .bind("created", utc(step.created()))
                .bind("job_run_id", fromOrEmpty(step.jobRunId(), String.class))
                .bind("outputs", fromOrEmpty(write(step.outputs()), String.class))
                .bind("progress", fromOrEmpty(step.progress(), String.class))
                .bind("state", fromOrEmpty(write(step.state()), String.class))
                .bind("next_poll_at", fromOrEmpty(step.nextPollAt() == null ? null : utc(step.nextPollAt()), OffsetDateTime.class))
                .bind("lock_name", fromOrEmpty(step.lockName(), String.class))
                .fetch().rowsUpdated()
                .map(rows -> rows > 0);
    }

    @Override
    public Mono<Void> markRunning(String workflowRunId, String taskName, int attempt, String jobRunId, Instant now) {
        return this.databaseClient.sql("update s_system.workflow_run_step set status = 'running', job_run_id = :job_run_id,"
                        + " updated = :now where workflow_run_id = :id and task_name = :task and attempt = :attempt"
                        + " and status = 'starting'")
                .bind("job_run_id", jobRunId)
                .bind("now", utc(now))
                .bind("id", workflowRunId)
                .bind("task", taskName)
                .bind("attempt", attempt)
                .then();
    }

    @Override
    public Mono<Void> markFinished(String workflowRunId, String taskName, int attempt, String status, String error, Instant now) {
        return this.databaseClient.sql("update s_system.workflow_run_step set status = :status, error = :error,"
                        + " updated = :now where workflow_run_id = :id and task_name = :task and attempt = :attempt"
                        + " and status in ('starting', 'running')")
                .bind("status", status)
                .bind("error", fromOrEmpty(error, String.class))
                .bind("now", utc(now))
                .bind("id", workflowRunId)
                .bind("task", taskName)
                .bind("attempt", attempt)
                .then();
    }

    @Override
    public Mono<Boolean> finishRun(String tenantId, String workflowRunId, String status, Instant now) {
        return this.databaseClient.sql("update s_system.workflow_run set status = :status, updated = :now"
                        + " where tenant_id = :tenant_id and id = :id and status = 'running'")
                .bind("status", status)
                .bind("now", now)
                .bind("tenant_id", tenantId)
                .bind("id", workflowRunId)
                .fetch().rowsUpdated()
                .map(rows -> rows > 0);
    }

    @Override
    public Mono<String> runStatus(String tenantId, String workflowRunId) {
        return this.databaseClient.sql("select status from s_system.workflow_run where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenantId)
                .bind("id", workflowRunId)
                .map((row, meta) -> row.get("status", String.class))
                .one();
    }

    @Override
    public Mono<Boolean> finish(String workflowRunId, String taskName, int attempt, String status, String error,
                                java.util.Map<String, Object> outputs, String progress, Instant now) {
        return this.databaseClient.sql("update s_system.workflow_run_step set status = :status, error = :error,"
                        + " outputs = coalesce(:outputs, outputs), progress = coalesce(:progress, progress), lease_until = null,"
                        + " next_poll_at = null, updated = :now"
                        + " where workflow_run_id = :id and task_name = :task and attempt = :attempt and status in ('starting', 'running')")
                .bind("status", status)
                .bind("error", fromOrEmpty(error, String.class))
                .bind("outputs", fromOrEmpty(write(outputs), String.class))
                .bind("progress", fromOrEmpty(progress, String.class))
                .bind("now", utc(now))
                .bind("id", workflowRunId)
                .bind("task", taskName)
                .bind("attempt", attempt)
                .fetch().rowsUpdated()
                .map(rows -> rows > 0);
    }

    @Override
    public Mono<Void> progress(String workflowRunId, String taskName, int attempt, java.util.Map<String, Object> state,
                               String progress, Instant nextPollAt, Instant now) {
        return this.databaseClient.sql("update s_system.workflow_run_step set state = coalesce(:state, state),"
                        + " progress = coalesce(:progress, progress), next_poll_at = :next, lease_until = null, updated = :now"
                        + " where workflow_run_id = :id and task_name = :task and attempt = :attempt and status = 'running'")
                .bind("state", fromOrEmpty(write(state), String.class))
                .bind("progress", fromOrEmpty(progress, String.class))
                .bind("next", fromOrEmpty(nextPollAt == null ? null : utc(nextPollAt), OffsetDateTime.class))
                .bind("now", utc(now))
                .bind("id", workflowRunId)
                .bind("task", taskName)
                .bind("attempt", attempt)
                .then();
    }

    @Override
    public Mono<Boolean> claim(String workflowRunId, String taskName, int attempt, Instant now, Instant leaseUntil) {
        return this.databaseClient.sql("update s_system.workflow_run_step set lease_until = :lease"
                        + " where workflow_run_id = :id and task_name = :task and attempt = :attempt and status = 'running'"
                        + " and next_poll_at is not null and next_poll_at <= :now and (lease_until is null or lease_until < :now)")
                .bind("lease", utc(leaseUntil))
                .bind("now", utc(now))
                .bind("id", workflowRunId)
                .bind("task", taskName)
                .bind("attempt", attempt)
                .fetch().rowsUpdated()
                .map(rows -> rows > 0);
    }

    @Override
    public Mono<Long> countLockHolders(String tenantId, String projectId, String lockName) {
        return this.databaseClient.sql("select count(*) as n from s_system.workflow_run_step s"
                        + " join s_system.workflow_run r on r.id = s.workflow_run_id"
                        + " where s.tenant_id = :tenant_id and s.lock_name = :lock and s.status in ('starting', 'running')"
                        + " and r.status = 'running' and r.project_id = :project_id")
                .bind("tenant_id", tenantId)
                .bind("lock", lockName)
                .bind("project_id", projectId)
                .map((row, meta) -> {
                    Number n = row.get("n", Number.class);
                    return n == null ? 0L : n.longValue();
                })
                .one()
                .defaultIfEmpty(0L);
    }

    @Override
    public Mono<Void> saveState(String workflowRunId, String taskName, int attempt, java.util.Map<String, Object> state) {
        return this.databaseClient.sql("update s_system.workflow_run_step set state = :state"
                        + " where workflow_run_id = :id and task_name = :task and attempt = :attempt and status = 'running'")
                .bind("state", fromOrEmpty(write(state), String.class))
                .bind("id", workflowRunId)
                .bind("task", taskName)
                .bind("attempt", attempt)
                .then();
    }
}

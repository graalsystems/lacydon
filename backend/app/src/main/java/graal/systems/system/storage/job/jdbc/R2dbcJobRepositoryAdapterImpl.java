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
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.core.Tenant;
import graal.systems.core.json.JsonUtils;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuples;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcJobRepositoryAdapterImpl implements JobRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, JobRun> runMapper = (row, meta) -> {
        JobRun jobRun = new JobRun();
        jobRun.setId(row.get("id", String.class));
        jobRun.setJobId(row.get("job_id", String.class));
        jobRun.setProjectId(row.get("project_id", String.class));
        jobRun.setInfrastructureId(row.get("infrastructure_id", String.class));
        jobRun.setDeviceId(row.get("device_id", String.class));
        jobRun.setName(row.get("name", String.class));
        jobRun.setStatus(row.get("status", String.class));
        jobRun.setParameters(JsonUtils.parseJson(getObjectMapper(), row.get("parameters", String.class), new TypeReference<>() {
        }));
        jobRun.setUpdated(row.get("updated", Instant.class));
        jobRun.setCreated(row.get("created", Instant.class));
        jobRun.setDescription(row.get("description", String.class));
        jobRun.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        jobRun.setContinuous(row.get("is_continuous", Boolean.class));
        jobRun.setOwner(row.get("owner", String.class));
        // Lot L05 (F4.2): the instance type chosen at launch (column of job-updates-1.16-run-instance-type-gpu).
        if (meta.contains("instance_type")) {
            jobRun.setInstanceType(row.get("instance_type", String.class));
        }
        // 2026-12-05: the external reference set at launch (job-updates-2026-12-05-run-external-ref).
        if (meta.contains("external_ref")) {
            jobRun.setExternalRef(row.get("external_ref", String.class));
        }
        // 2026-10-26: the actual start, beginning of the billed duration (job-updates-2026-10-26-run-started-at).
        if (meta.contains("started_at")) {
            java.time.OffsetDateTime started = row.get("started_at", java.time.OffsetDateTime.class);
            jobRun.setStartedAt(started == null ? null : started.toInstant());
        }
        // ADR 0085 (lot E4): the delivery to the agent device, joined through RUN_DELIVERY_JOIN (no N+1).
        if (meta.contains("delivery_state") && row.get("delivery_state", String.class) != null) {
            java.time.OffsetDateTime at = row.get("delivery_at", java.time.OffsetDateTime.class);
            jobRun.setDelivery(new graal.systems.system.RunDelivery(graal.systems.system.RunDelivery.state(row.get("delivery_state", String.class)),
                    at == null ? null : at.toInstant(), row.get("delivery_reason", String.class)));
        }
        return jobRun;
    };

    public final BiFunction<Row, RowMetadata, Job> jobMapper = (row, meta) -> {
        Job job = new Job();
        job.setId(row.get("id", String.class));
        job.setProjectId(row.get("project_id", String.class));
        job.setIdentityId(row.get("identity_id", String.class));
        job.setScope(row.get("scope", String.class));
        job.setName(row.get("name", String.class));
        job.setParameters(JsonUtils.parseJson(getObjectMapper(), row.get("parameters", String.class), new TypeReference<>() {
        }));
        job.setUpdated(row.get("updated", Instant.class));
        job.setCreated(row.get("created", Instant.class));
        job.setDescription(row.get("description", String.class));
        job.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        job.setLabels(JsonUtils.parseJson(getObjectMapper(), row.get("labels", String.class), new TypeReference<>() {
        }));
        job.setNotifications(JsonUtils.parseJson(getObjectMapper(), row.get("notifications", String.class), new TypeReference<>() {
        }));
        job.setSla(JsonUtils.parseJson(getObjectMapper(), row.get("sla", String.class), new TypeReference<>() {
        }));
        job.setLibraries(JsonUtils.parseJson(getObjectMapper(), row.get("libraries", String.class), new TypeReference<>() {
        }));
        job.setSecrets(JsonUtils.parseJson(getObjectMapper(), row.get("secrets", String.class), new TypeReference<>() {
        }));
        job.setMaxRetries(row.get("max_retries", Integer.class));
        job.setTimeoutSeconds(row.get("timeout_seconds", Long.class));
        job.setOptions(JsonUtils.parseJson(getObjectMapper(), row.get("options", String.class), new TypeReference<>() {
        }));
        job.setSchedule(JsonUtils.parseJson(getObjectMapper(), row.get("schedule", String.class), new TypeReference<>() {
        }));
        job.setContinuous(row.get("is_continuous", Boolean.class));
        job.setOwner(row.get("owner", String.class));
        return job;
    };

    public BiFunction<Row, RowMetadata, Long> totalMapper = (row, meta) -> row.get("total", Long.class);

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    @Override
    public Mono<RunStats> getStatsByProject(Tenant tenant, Project project) {
        String sql = "select status, count(*) as result from s_system.run as run left join s_system.job on job.id = job_id where run.tenant_id = :tenant_id and run.project_id = :project_id group by status";
        DatabaseClient.GenericExecuteSpec spec = this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId());
        return getStatsFromSpec(spec);
    }

    @Override
    public Mono<RunStats> getStatsByJobId(Tenant tenant, String jobId) {
        String sql = "select status, count(*) as result from s_system.run where tenant_id = :tenant_id and job_id = :job_id group by status";
        DatabaseClient.GenericExecuteSpec spec = this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .bind("job_id", jobId);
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
    public Mono<Page<Job>> findJobsWithUserScopeByProject(Tenant tenant, Project project, Optional<String> type, Pageable pageable) {
        // BOUND filters, never concatenated into the SQL (SQL injection found on 2026-10-06).
        java.util.Map<String, Object> filters = new java.util.HashMap<>();
        String resultsSql = "select * from s_system.job where tenant_id = :tenant_id and project_id = :project_id and scope = 'user'";
        String countSql = "select count(*) as total from s_system.job where tenant_id = :tenant_id and project_id = :project_id and scope = 'user'";

        if (type.isPresent()) {
            resultsSql += " and options::json ->> 'type' = :f_type";
            filters.put("f_type", type.get());
            countSql += " and options::json ->> 'type' = :f_type";
        }
        resultsSql += " order by created desc";
        resultsSql += " limit :limit offset :offset";
        return Mono.zip(
                        this.databaseClient
                                .sql(resultsSql)
                                .bindValues(filters)
                                .bind("tenant_id", tenant.getId())
                                .bind("project_id", project.getId())
                                .bind("limit", pageable.getPageSize())
                                .bind("offset", pageable.getOffset())
                                .map(this.jobMapper)
                                .all()
                                .collectList(),
                        this.databaseClient
                                .sql(countSql)
                                .bindValues(filters)
                                .bind("tenant_id", tenant.getId())
                                .bind("project_id", project.getId())
                                .map(this.totalMapper)
                                .one()
                )
                .map(r -> new PageImpl<>(r.getT1(), pageable, r.getT2())); // TODO
    }

    @Override
    public Mono<Job> createJob(Tenant tenant, Project project, Job job) {
        return this.databaseClient
                .sql("""
                        insert into s_system.job (
                            id, 
                            identity_id, 
                            scope, 
                            tenant_id, 
                            project_id, 
                            created,
                            description, 
                            max_retries, 
                            metadata,
                            labels,
                            name,
                            notifications,
                            sla,
                            libraries,
                            secrets,
                            options,
                            parameters,
                            schedule,
                            timeout_seconds,
                            updated,
                            owner,
                            is_continuous
                        ) values (
                            :id, 
                            :identity_id, 
                            :scope,
                            :tenant_id,
                            :project_id,
                            :created, 
                            :description, 
                            :max_retries, 
                            :metadata,
                            :labels,
                            :name,
                            :notifications,
                            :sla,
                            :libraries,
                            :secrets,
                            :options,
                            :parameters,
                            :schedule,
                            :timeout_seconds,
                            :updated,
                            :owner,
                            :is_continuous
                        )
                        """)
                .bind("id", job.getId())
                // S6 — `bind` REFUSES null ("Value for parameter identity_id must not be null. Use
                // bindNull(…) instead"), and the exception came out as a 500 `UNKNOWN`: measured on
                // 2026-09-26 on k3d, `POST /projects/{id}/jobs` with a job without `identity_id`.
                // Yet the identity is OPTIONAL — a job that does not call the API does not need one
                // (see KubernetesJobSchedulerAdapter#findOptionalIdentity). Same trap for
                // `scope` and `schedule`, both nullable: `fromOrEmpty` is the pattern already
                // used for the ten other columns of this query.
                .bind("identity_id", fromOrEmpty(job.getIdentityId(), String.class))
                .bind("scope", fromOrEmpty(job.getScope(), String.class))
                .bind("tenant_id", tenant.getId())
                .bind("project_id", job.getProjectId())
                .bind("created", job.getCreated())
                .bind("description", fromOrEmpty(job.getDescription(), String.class))
                .bind("max_retries", job.getMaxRetries())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, job.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, job.getLabels(), new TypeReference<>() {
                }), String.class))
                .bind("name", job.getName())
                .bind("notifications", fromOrEmpty(JsonUtils.toJson(this.objectMapper, job.getNotifications(), new TypeReference<>() {
                }), String.class))
                .bind("sla", fromOrEmpty(JsonUtils.toJson(this.objectMapper, job.getSla(), new TypeReference<>() {
                }), String.class))
                .bind("libraries", fromOrEmpty(JsonUtils.toJson(this.objectMapper, job.getLibraries(), new TypeReference<>() {
                }), String.class))
                .bind("secrets", fromOrEmpty(JsonUtils.toJson(this.objectMapper, job.getSecrets(), new TypeReference<>() {
                }), String.class))
                .bind("options", JsonUtils.toJson(this.objectMapper, job.getOptions(), new TypeReference<>() {
                }))
                .bind("parameters", fromOrEmpty(JsonUtils.toJson(this.objectMapper, job.getParameters(), new TypeReference<>() {
                }), String.class))
                // `toJson` returns null for an absent schedule, and a job WITHOUT a schedule is the common
                // case: without `fromOrEmpty`, no unscheduled job could have been written.
                .bind("schedule", fromOrEmpty(JsonUtils.toJson(this.objectMapper, job.getSchedule(), new TypeReference<>() {
                }), String.class))
                .bind("timeout_seconds", job.getTimeoutSeconds())
                .bind("updated", job.getUpdated())
                .bind("is_continuous", job.isContinuous())
                .bind("owner", fromOrEmpty(job.getOwner(), String.class))
                .then()
                .thenReturn(job);
    }

    @Override
    public Mono<Void> deleteRunForJob(Tenant tenant, Job job) {
        return this.databaseClient
                .sql("delete from s_system.run where tenant_id = :tenant_id and job_id = :job_id")
                .bind("tenant_id", tenant.getId())
                .bind("job_id", job.getId())
                .then();
    }

    @Override
    public Mono<Void> deleteRunForProject(Tenant tenant, Project project) {
        return this.databaseClient
                .sql("delete from s_system.run where tenant_id = :tenant_id and project_id = :project_id")
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId())
                .then();
    }

    @Override
    public Mono<Void> deleteJobForProject(Tenant tenant, Project project) {
        return this.databaseClient
                .sql("delete from s_system.job where tenant_id = :tenant_id and project_id = :project_id")
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId())
                .then();
    }

    @Override
    public Flux<String> findJobIdsForProject(Tenant tenant, Project project) {
        return this.databaseClient
                .sql("select id from s_system.job where tenant_id = :tenant_id and project_id = :project_id")
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId())
                .map(row -> row.get("id", String.class))
                .all();
    }

    @Override
    public Mono<Void> deleteJob(Tenant tenant, Job job) {
        return this.databaseClient
                .sql("delete from s_system.job where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", job.getId())
                .fetch().rowsUpdated()
                // Debt 29: zero rows deleted = nothing happened → 404, not 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.JOB_NOT_FOUND.getError(job.getId())));
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Job> findJobsWithUserScope(Tenant tenant, Optional<String> type) {
        // BOUND filters, never concatenated into the SQL (SQL injection found on 2026-10-06).
        java.util.Map<String, Object> filters = new java.util.HashMap<>();
        String sql = "select * from s_system.job where tenant_id = :tenant_id and scope = 'user'";
        if (type.isPresent()) {
            sql += " and options::json ->> 'type' = :f_type";
            filters.put("f_type", type.get());
        }
        sql += " order by created desc";
        return this.databaseClient
                .sql(sql)
                .bindValues(filters)
                .bind("tenant_id", tenant.getId())
                .map(this.jobMapper)
                .all();
    }

    public Mono<Page<Job>> findJobsWithUserScope(Tenant tenant, Optional<String> type, Pageable pageable) {
        // BOUND filters, never concatenated into the SQL (SQL injection found on 2026-10-06).
        java.util.Map<String, Object> filters = new java.util.HashMap<>();
        String resultsSql = "select * from s_system.job where tenant_id = :tenant_id and scope = 'user'";
        String countSql = "select count(*) as total from s_system.job where tenant_id = :tenant_id and scope = 'user'";

        if (type.isPresent()) {
            resultsSql += " and options::json ->> 'type' = :f_type";
            filters.put("f_type", type.get());
            countSql += " and options::json ->> 'type' = :f_type";
        }
        resultsSql += " order by created desc";
        resultsSql += " limit :limit offset :offset";

        return Mono.zip(
                        this.databaseClient
                                .sql(resultsSql)
                                .bindValues(filters)
                                .bind("tenant_id", tenant.getId())
                                .bind("limit", pageable.getPageSize())
                                .bind("offset", pageable.getOffset())
                                .map(this.jobMapper)
                                .all()
                                .collectList(),
                        this.databaseClient
                                .sql(countSql)
                                .bindValues(filters)
                                .bind("tenant_id", tenant.getId())
                                .map(this.totalMapper)
                                .one()
                )
                .map(r -> new PageImpl<>(r.getT1(), pageable, r.getT2())); // TODO
    }

    @Override
    public Flux<RunWithJob> findLatestRunsByProjectWithUserScope(Tenant tenant, Project project, Integer number, Optional<String> status, Optional<String> externalRef) {
        // BOUND filters, never concatenated into the SQL (SQL injection found on 2026-10-06).
        java.util.Map<String, Object> filters = new java.util.HashMap<>();
        String sql = "select * from s_system.run left join s_system.job on job.id = job_id where run.tenant_id = :tenant_id and run.project_id = :project_id and scope = 'user'";

        if (status.isPresent()) {
            sql += " and status = :f_status";
            filters.put("f_status", status.get());
        }
        if (externalRef.isPresent()) {
            // Run column (the join on job has none of the same name); value BOUND like the other filters.
            sql += " and run.external_ref = :f_external_ref";
            filters.put("f_external_ref", externalRef.get());
        }

        sql = sql + " order by run.created desc";
        if (this.databaseClient.getConnectionFactory().getMetadata().getName().equalsIgnoreCase("Microsoft SQL Server")) {
            sql = sql + " OFFSET 0 ROWS FETCH FIRST " + number + " ROWS ONLY";
        } else if (this.databaseClient.getConnectionFactory().getMetadata().getName().equalsIgnoreCase("PostgreSQL")) {
            sql = sql + " limit " + number;
        }

        DatabaseClient.GenericExecuteSpec spec = this.databaseClient
                .sql(sql)
                .bindValues(filters)
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId());
        return getRunWithJob(tenant, spec);
    }

    /** Key space of the advisory locks of launches ("QUOT"): collides neither with the election nor with migrations. */
    static final int RUN_LAUNCH_LOCK_CLASS = 0x51554F54;

    @Override
    public Mono<Void> lockRunLaunches(Tenant tenant) {
        if (!"PostgreSQL".equalsIgnoreCase(this.databaseClient.getConnectionFactory().getMetadata().getName())) {
            return Mono.empty();
        }
        // Wait bounded by lock_timeout (graal.db.lock-timeout, 5 s): beyond that, 503 DATABASE_BUSY
        // with Retry-After — a tenant launching in bursts does not tie up the pool.
        return this.databaseClient
                .sql("select pg_advisory_xact_lock(:lock_class, hashtext(:tenant_id))")
                .bind("lock_class", RUN_LAUNCH_LOCK_CLASS)
                .bind("tenant_id", tenant.getId())
                .fetch().rowsUpdated()
                .then();
    }

    /** Key space of the lock of connection tests ("CTST"): collides neither with launches nor with the election. */
    static final int CONNECTION_TEST_LOCK_CLASS = 0x43545354;

    @Override
    public Mono<Boolean> tryLockConnectionTest(Tenant tenant, String key) {
        if (!"PostgreSQL".equalsIgnoreCase(this.databaseClient.getConnectionFactory().getMetadata().getName())) {
            return Mono.just(true);
        }
        return this.databaseClient
                .sql("select pg_try_advisory_xact_lock(:lock_class, hashtext(:key)) as locked")
                .bind("lock_class", CONNECTION_TEST_LOCK_CLASS)
                .bind("key", tenant.getId() + "/" + key)
                .map((row, meta) -> Boolean.TRUE.equals(row.get("locked", Boolean.class)))
                .one()
                .defaultIfEmpty(false);
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<RunWithJob> findRunsOnInfrastructuresByStatuses(Tenant tenant, Collection<String> statuses) {
        if (statuses == null || statuses.isEmpty()) {
            return Flux.empty();
        }
        // `run.*` only: a `select *` join would return two `id` columns. The job is re-read afterwards
        // by getRunWithJob (a run whose job has disappeared is not returned).
        DatabaseClient.GenericExecuteSpec spec = this.databaseClient
                .sql("select run.* from s_system.run as run where run.tenant_id = :tenant_id "
                        + "and run.infrastructure_id is not null and lower(run.status) in (:statuses)")
                .bind("tenant_id", tenant.getId())
                .bind("statuses", statuses.stream().map(s -> s.toLowerCase(Locale.ROOT)).toList());
        return getRunWithJob(tenant, spec);
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<RunWithJob> findRunsByOwnerSince(Tenant tenant, String owner, java.time.Instant since) {
        if (owner == null || owner.isBlank() || since == null) {
            return Flux.empty();
        }
        DatabaseClient.GenericExecuteSpec spec = this.databaseClient
                .sql("select run.* from s_system.run as run where run.tenant_id = :tenant_id and run.owner = :owner "
                        + "and run.created >= :since order by run.created desc")
                .bind("tenant_id", tenant.getId())
                .bind("owner", owner)
                .bind("since", since);
        return getRunWithJob(tenant, spec);
    }

    @Override
    public Flux<RunWithJob> findLatestRunsWithUserScope(Tenant tenant, Integer number, Optional<String> status, Optional<String> externalRef) {
        // BOUND filters, never concatenated into the SQL (SQL injection found on 2026-10-06).
        java.util.Map<String, Object> filters = new java.util.HashMap<>();
        String sql = "select * from s_system.run left join s_system.job on job.id = job_id where run.tenant_id = :tenant_id and scope = 'user'";

        if (status.isPresent()) {
            sql += " and status = :f_status";
            filters.put("f_status", status.get());
        }
        if (externalRef.isPresent()) {
            // Run column (the join on job has none of the same name); value BOUND like the other filters.
            sql += " and run.external_ref = :f_external_ref";
            filters.put("f_external_ref", externalRef.get());
        }

        sql = sql + " order by run.created desc";
        if (this.databaseClient.getConnectionFactory().getMetadata().getName().equalsIgnoreCase("Microsoft SQL Server")) {
            sql = sql + " OFFSET 0 ROWS FETCH FIRST " + number + " ROWS ONLY";
        } else if (this.databaseClient.getConnectionFactory().getMetadata().getName().equalsIgnoreCase("PostgreSQL")) {
            sql = sql + " limit " + number;
        }

        DatabaseClient.GenericExecuteSpec spec = this.databaseClient
                .sql(sql)
                .bindValues(filters)
                .bind("tenant_id", tenant.getId());
        return getRunWithJob(tenant, spec);
    }

    /** For how many runs one statement reads the jobs. */
    private static final int RUNS_PER_READ = 500;

    /**
     * The runs of the statement with their job, in its order. A run whose job has disappeared is not returned.
     *
     * <p>The runs are read whole, then their jobs by sets. One read per run behind the open list of runs goes
     * through a single connection inside a transaction, which refuses the statement past the 256th that waits:
     * the list failed, or came back with jobs taken for unreadable, whose size a launch then did not count for
     * its quota.</p>
     */
    private Flux<RunWithJob> getRunWithJob(Tenant tenant, DatabaseClient.GenericExecuteSpec spec) {
        return spec
                .map((row, meta) -> this.runMapper.apply(row, meta))
                .all()
                .collectList()
                .flatMapMany(runs -> Flux.fromIterable(runs).buffer(RUNS_PER_READ))
                .concatMap(runs -> jobsOf(tenant, runs)
                        .flatMapIterable(jobs -> runs.stream()
                                .filter(run -> jobs.containsKey(run.getId()))
                                .map(run -> {
                                    RunWithJob runWithJob = new RunWithJob();
                                    runWithJob.setRun(run);
                                    runWithJob.setJob(jobs.get(run.getId()));
                                    return runWithJob;
                                })
                                .toList()));
    }

    /** The job of each of these runs, by run id. One object per run: the size a run asked for is written on its job ({@link RunInstanceType}). */
    private Mono<Map<String, Job>> jobsOf(Tenant tenant, List<JobRun> runs) {
        return this.databaseClient
                .sql("select run.id as of_run, job.* from s_system.run join s_system.job on job.tenant_id = run.tenant_id and job.id = run.job_id "
                        + "where run.tenant_id = :tenant_id and run.id in (:ids)")
                .bind("tenant_id", tenant.getId())
                .bind("ids", runs.stream().map(JobRun::getId).toList())
                .map((row, meta) -> Map.entry(row.get("of_run", String.class), readableOrIdOnly(row, meta)))
                .all()
                .collectMap(Map.Entry::getKey, Map.Entry::getValue);
    }

    /**
     * A job that THIS binary cannot re-read (options type from another version, damaged row) must not fail the
     * whole list: it serves the quota of EVERY launch of the tenant, which then came out as a 500 (measured on
     * 2026-10-11 on the shared stack: a {@code spring-batch} run in progress, written by another branch, blocked
     * every launch). It is counted without options (RunFootprint: no known pod) and named in the log, without the
     * default timeout of a job either: that one took the run out of the count after an hour. Only the row is
     * forgiven: a statement that fails is a failure of the list.
     */
    private Job readableOrIdOnly(Row row, RowMetadata meta) {
        try {
            return this.jobMapper.apply(row, meta);
        } catch (RuntimeException e) {
            Job unreadable = new Job();
            unreadable.setId(row.get("id", String.class));
            unreadable.setTimeoutSeconds(null);
            log.warn("Job {} unreadable for run {} ({}): counted without options", unreadable.getId(), row.get("of_run", String.class), e.getMessage());
            return unreadable;
        }
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Job> findJobByJobId(Tenant tenant, String jobId) {
        return this.databaseClient
                .sql("select * from s_system.job where tenant_id = :tenant_id and id = :job_id")
                .bind("tenant_id", tenant.getId())
                .bind("job_id", jobId)
                .map(jobMapper)
                .one();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Job> findUserJobsByProjectAndName(Tenant tenant, String projectId, String name) {
        return this.databaseClient
                .sql("select * from s_system.job where tenant_id = :tenant_id and project_id = :project_id and name = :name and scope = 'user'")
                .bind("tenant_id", tenant.getId())
                .bind("project_id", projectId)
                .bind("name", name)
                .map(jobMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Job> findSystemJobsByProjectAndName(Tenant tenant, String projectId, String name) {
        return this.databaseClient
                .sql("select * from s_system.job where tenant_id = :tenant_id and project_id = :project_id and name = :name and scope = 'system' order by created, id")
                .bind("tenant_id", tenant.getId())
                .bind("project_id", projectId)
                .bind("name", name)
                .map(jobMapper)
                .all();
    }

    @Override
    public Mono<JobRun> createRunForJob(Tenant tenant, Job job, JobRun jobRun) {
        return this.databaseClient
                .sql("""
                        insert into s_system.run (
                            id, 
                            tenant_id, 
                            project_id, 
                            job_id,
                            infrastructure_id,
                            device_id,
                            created,
                            description,
                            is_continuous, 
                            metadata,
                            name,
                            owner,
                            status,
                            parameters,
                            updated,
                            instance_type,
                            external_ref
                        ) values (
                            :id,
                            :tenant_id,
                            :project_id,
                            :job_id, 
                            :infrastructure_id, 
                            :device_id, 
                            :created,
                            :description,
                            :is_continuous,
                            :metadata,
                            :name,
                            :owner,
                            :status,
                            :parameters,
                            :updated,
                            :instance_type,
                            :external_ref
                        )
                        """)
                .bind("id", jobRun.getId())
                .bind("tenant_id", tenant.getId())
                .bind("project_id", jobRun.getProjectId())
                .bind("job_id", jobRun.getJobId())
                .bind("infrastructure_id", fromOrEmpty(jobRun.getInfrastructureId(), String.class))
                .bind("device_id", fromOrEmpty(jobRun.getDeviceId(), String.class))
                .bind("created", jobRun.getCreated())
                .bind("description", fromOrEmpty(jobRun.getDescription(), String.class))
                .bind("is_continuous", jobRun.isContinuous())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, jobRun.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("name", jobRun.getName())
                .bind("owner", fromOrEmpty(jobRun.getOwner(), String.class))
                .bind("status", jobRun.getStatus())
                .bind("parameters", fromOrEmpty(JsonUtils.toJson(this.objectMapper, jobRun.getParameters(), new TypeReference<>() {
                }), String.class))
                .bind("updated", jobRun.getUpdated())
                .bind("instance_type", fromOrEmpty(jobRun.getInstanceType(), String.class))
                .bind("external_ref", fromOrEmpty(jobRun.getExternalRef(), String.class))
                .then()
                .thenReturn(jobRun)
                ;
    }

    @Override
    public Mono<JobRun> updateRun(Tenant tenant, Job job, JobRun jobRun) {
        // Write by the scheduler (event watcher, launch): zero rows is not an
        // error there — cutting it off would interrupt the billed usage that follows (debt 29, 2026-10-06).
        return runUpdate(tenant, job, jobRun)
                .then()
                .thenReturn(jobRun);
    }

    @Override
    public Mono<JobRun> updateExistingRun(Tenant tenant, Job job, JobRun jobRun) {
        // API PATCH: the row read by the handler may have disappeared before the write (concurrent
        // DELETE); zero rows = 404 RUN_NOT_FOUND, no longer a 200 on a run that no longer exists.
        return runUpdate(tenant, job, jobRun)
                .fetch().rowsUpdated()
                .flatMap(NothingWrittenException.atLeastOne(jobRun, () -> StandardErrorCodes.RUN_NOT_FOUND.getError(jobRun.getId(), job.getId())));
    }

    /** The terminal statuses as SQL literals (code constants, never an input). */
    static final String TERMINAL_SQL = graal.systems.system.RunStatuses.TERMINAL.stream().sorted()
            .map(s -> "'" + s + "'").collect(java.util.stream.Collectors.joining(", "));

    @Override
    public Mono<Boolean> transitionRun(Tenant tenant, Job job, JobRun jobRun, boolean finishing) {
        return this.databaseClient
                .sql("update s_system.run set status = :status, metadata = :metadata, updated = :updated"
                        // The start is set only once: the first `started` wins, a replay does not move it.
                        + ", started_at = coalesce(started_at, :started_at)"
                        + (finishing ? ", finished_at = :updated" : "")
                        + " where tenant_id = :tenant_id and job_id = :job_id and id = :id and finished_at is null"
                        + " and (status is null or lower(status) not in (" + TERMINAL_SQL + ") or lower(status) = lower(:status))")
                .bind("status", jobRun.getStatus())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, jobRun.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("updated", jobRun.getUpdated())
                .bind("started_at", fromOrEmpty(jobRun.getStartedAt() == null ? null : jobRun.getStartedAt().atOffset(java.time.ZoneOffset.UTC), java.time.OffsetDateTime.class))
                .bind("tenant_id", tenant.getId())
                .bind("job_id", job.getId())
                .bind("id", jobRun.getId())
                .fetch().rowsUpdated()
                .map(n -> n > 0);
    }

    private org.springframework.r2dbc.core.DatabaseClient.GenericExecuteSpec runUpdate(Tenant tenant, Job job, JobRun jobRun) {
        return this.databaseClient
                .sql("""
                        update s_system.run set 
                        name = :name,
                        status = :status,
                        description = :description, 
                        metadata = :metadata,
                        parameters = :parameters,
                        updated = :updated
                        where tenant_id = :tenant_id and job_id = :job_id and id = :id
                        """)
                .bind("description", fromOrEmpty(jobRun.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, jobRun.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("name", jobRun.getName())
                .bind("status", jobRun.getStatus())
                .bind("parameters", fromOrEmpty(JsonUtils.toJson(this.objectMapper, jobRun.getParameters(), new TypeReference<>() {
                }), String.class))
                .bind("updated", jobRun.getUpdated())
                .bind("tenant_id", tenant.getId())
                .bind("job_id", job.getId())
                .bind("id", jobRun.getId());
    }

    @Override
    public Mono<Job> updateJob(Tenant tenant, Job job) {
        return this.databaseClient
                .sql("""
                        update s_system.job set 
                        description = :description, 
                        max_retries = :max_retries,
                        metadata = :metadata,
                        labels = :labels,
                        name = :name,
                        notifications = :notifications,
                        sla = :sla,
                        libraries = :libraries,
                        secrets = :secrets,
                        options = :options,
                        parameters = :parameters,
                        schedule = :schedule,
                        timeout_seconds = :timeout_seconds,
                        identity_id = :identity_id,
                        updated = :updated
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("id", job.getId())
                .bind("tenant_id", tenant.getId())
                .bind("description", fromOrEmpty(job.getDescription(), String.class))
                .bind("max_retries", job.getMaxRetries())
                .bind("identity_id", fromOrEmpty(job.getIdentityId(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, job.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, job.getLabels(), new TypeReference<>() {
                }), String.class))
                .bind("name", job.getName())
                .bind("notifications", fromOrEmpty(JsonUtils.toJson(this.objectMapper, job.getNotifications(), new TypeReference<>() {
                }), String.class))
                .bind("sla", fromOrEmpty(JsonUtils.toJson(this.objectMapper, job.getSla(), new TypeReference<>() {
                }), String.class))
                .bind("libraries", fromOrEmpty(JsonUtils.toJson(this.objectMapper, job.getLibraries(), new TypeReference<>() {
                }), String.class))
                .bind("secrets", fromOrEmpty(JsonUtils.toJson(this.objectMapper, job.getSecrets(), new TypeReference<>() {
                }), String.class))
                .bind("options", JsonUtils.toJson(this.objectMapper, job.getOptions(), new TypeReference<>() {
                }))
                .bind("parameters", fromOrEmpty(JsonUtils.toJson(this.objectMapper, job.getParameters(), new TypeReference<>() {
                }), String.class))
                // `toJson` returns null for an absent schedule, and a job WITHOUT a schedule is the common
                // case: without `fromOrEmpty`, no unscheduled job could have been written.
                .bind("schedule", fromOrEmpty(JsonUtils.toJson(this.objectMapper, job.getSchedule(), new TypeReference<>() {
                }), String.class))
                .bind("timeout_seconds", job.getTimeoutSeconds())
                .bind("updated", job.getUpdated())
                .fetch().rowsUpdated()
                // Debt 29: zero rows written = the resource is no longer there (or out of scope) → 404, not 200.
                .flatMap(NothingWrittenException.atLeastOne(job, () -> StandardErrorCodes.JOB_NOT_FOUND.getError(job.getId())))
                ;
    }

    /**
     * The last {@code run} command (or {@code desired}, for a service) of a run on an agent device, joined
     * to the run in the SAME query ({@code device_message(run_id)} index): the list of runs remains a single query.
     */
    static final String RUN_DELIVERY_SELECT = "select r.*, d.state as delivery_state, d.reason as delivery_reason, d.at as delivery_at"
            + " from s_system.run r left join lateral (select m.state, m.reason, coalesce(m.acked_at, m.sent_at, m.updated) as at"
            + " from s_system.device_message m where m.tenant_id = r.tenant_id and m.run_id = r.id and m.kind in ('run', 'desired')"
            + " order by m.created desc, m.id desc limit 1) d on true";

    @Transactional(readOnly = true)
    @Override
    public Flux<JobRun> findRunsByJobId(Tenant tenant, Job job) {
        return this.databaseClient
                .sql(RUN_DELIVERY_SELECT + " where r.tenant_id = :tenant_id and r.job_id = :job_id order by r.created desc")
                .bind("tenant_id", tenant.getId())
                .bind("job_id", job.getId())
                .map(this.runMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<JobRun> findRunTargetsByJobId(Tenant tenant, Job job) {
        return this.databaseClient
                .sql("select distinct infrastructure_id, device_id from s_system.run where tenant_id = :tenant_id and job_id = :job_id")
                .bind("tenant_id", tenant.getId())
                .bind("job_id", job.getId())
                .map((row, metadata) -> {
                    JobRun target = new JobRun();
                    target.setInfrastructureId(row.get("infrastructure_id", String.class));
                    target.setDeviceId(row.get("device_id", String.class));
                    return target;
                })
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<JobRun> findRunTargetsByProject(Tenant tenant, graal.systems.system.Project project) {
        return this.databaseClient
                .sql("select distinct infrastructure_id, device_id from s_system.run where tenant_id = :tenant_id and project_id = :project_id")
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId())
                .map((row, metadata) -> {
                    JobRun target = new JobRun();
                    target.setInfrastructureId(row.get("infrastructure_id", String.class));
                    target.setDeviceId(row.get("device_id", String.class));
                    return target;
                })
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<JobRun> findRunByJobIdAndRunId(Tenant tenant, String jobId, String runId) {
        return this.databaseClient
                .sql(RUN_DELIVERY_SELECT + " where r.tenant_id = :tenant_id and r.job_id = :job_id and r.id = :run_id")
                .bind("tenant_id", tenant.getId())
                .bind("job_id", jobId)
                .bind("run_id", runId)
                .map(this.runMapper)
                .one();
    }

    @Override
    public Mono<Void> deleteRunForJob(Tenant tenant, Job job, JobRun jobRun) {
        return this.databaseClient
                .sql("delete from s_system.run where tenant_id = :tenant_id and job_id = :job_id and id = :run_id")
                .bind("tenant_id", tenant.getId())
                .bind("job_id", job.getId())
                .bind("run_id", jobRun.getId())
                .fetch().rowsUpdated()
                // Debt 29: zero rows deleted = nothing happened → 404, not 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.RUN_NOT_FOUND.getError(jobRun.getId(), job.getId())));
    }
}

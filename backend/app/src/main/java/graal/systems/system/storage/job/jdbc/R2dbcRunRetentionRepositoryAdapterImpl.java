package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.adapter.RunRetentionRepositoryAdapter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import graal.systems.system.RunMeasure;
import graal.systems.system.RunMeasures;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/** {@code run_log} and {@code run_report} (changelog {@code job-updates-2026-10-21-run-exploitation}). */
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcRunRetentionRepositoryAdapterImpl implements RunRetentionRepositoryAdapter {

    private final DatabaseClient databaseClient;

    @Override
    public Mono<Void> saveLog(Tenant tenant, String jobId, String runId, String content, boolean truncated, Instant at) {
        return this.databaseClient.sql("""
                        insert into s_system.run_log(tenant_id, run_id, job_id, content, truncated, created)
                        values (:tenant_id, :run_id, :job_id, :content, :truncated, :created)
                        on conflict (tenant_id, run_id) do update
                        set job_id = excluded.job_id, content = excluded.content, truncated = excluded.truncated, created = excluded.created
                        """)
                .bind("tenant_id", tenant.getId()).bind("run_id", runId).bind("job_id", jobId)
                .bind("content", content).bind("truncated", truncated).bind("created", at.atOffset(ZoneOffset.UTC))
                .then();
    }

    @Override
    public Mono<String> findLog(Tenant tenant, String runId) {
        return this.databaseClient.sql("select content from s_system.run_log where tenant_id = :tenant_id and run_id = :run_id")
                .bind("tenant_id", tenant.getId()).bind("run_id", runId)
                .map((row, meta) -> row.get("content", String.class)).one();
    }

    @Override
    public Mono<Void> saveReport(Tenant tenant, String jobId, String runId, String document, Instant at) {
        return this.databaseClient.sql("""
                        insert into s_system.run_report(tenant_id, run_id, job_id, document, created)
                        values (:tenant_id, :run_id, :job_id, :document, :created)
                        on conflict (tenant_id, run_id) do update
                        set job_id = excluded.job_id, document = excluded.document, created = excluded.created
                        """)
                .bind("tenant_id", tenant.getId()).bind("run_id", runId).bind("job_id", jobId)
                .bind("document", document).bind("created", at.atOffset(ZoneOffset.UTC))
                .then();
    }

    @Override
    public Mono<String> findReport(Tenant tenant, String runId) {
        return this.databaseClient.sql("select document from s_system.run_report where tenant_id = :tenant_id and run_id = :run_id")
                .bind("tenant_id", tenant.getId()).bind("run_id", runId)
                .map((row, meta) -> row.get("document", String.class)).one();
    }

    private static final tools.jackson.databind.json.JsonMapper JSON = tools.jackson.databind.json.JsonMapper.builder().build();
    private static final String ADDITIVE = RunMeasures.ADDITIVE_UNITS.stream().sorted()
            .map(u -> "'" + u + "'").collect(java.util.stream.Collectors.joining(","));

    @Override
    public Mono<Void> saveMeasures(Tenant tenant, String jobId, String runId, List<RunMeasure> measures, Instant at) {
        if (measures == null || measures.isEmpty()) {
            return Mono.empty();
        }
        return Flux.fromIterable(measures).concatMap(m -> this.databaseClient.sql("""
                        insert into s_system.run_metric(tenant_id, job_id, run_id, name, dims, value, unit, at)
                        values (:tenant_id, :job_id, :run_id, :name, cast(:dims as jsonb), :value, :unit, :at)
                        on conflict (tenant_id, run_id, name, dims) do update
                        set value = excluded.value, unit = excluded.unit, at = excluded.at
                        """)
                .bind("tenant_id", tenant.getId()).bind("job_id", jobId).bind("run_id", runId).bind("name", m.getName())
                .bind("dims", JSON.writeValueAsString(m.getDimensions() == null ? Map.of() : new java.util.TreeMap<>(m.getDimensions())))
                .bind("value", m.getValue()).bind("unit", m.getUnit()).bind("at", at.atOffset(ZoneOffset.UTC))
                .then()).then();
    }

    @Override
    public Flux<RunMeasure> findMeasures(Tenant tenant, String runId) {
        return this.databaseClient.sql("""
                        select name, cast(dims as text) as dims, value, unit, at from s_system.run_metric
                        where tenant_id = :tenant_id and run_id = :run_id order by name, cast(dims as text)
                        """)
                .bind("tenant_id", tenant.getId()).bind("run_id", runId)
                .map((row, meta) -> {
                    RunMeasure m = new RunMeasure();
                    m.setName(row.get("name", String.class));
                    m.setValue(row.get("value", Double.class));
                    m.setUnit(row.get("unit", String.class));
                    m.setAt(row.get("at", java.time.OffsetDateTime.class).toInstant());
                    Map<String, String> dims = new java.util.LinkedHashMap<>();
                    JSON.readTree(row.get("dims", String.class)).properties()
                            .forEach(e -> dims.put(e.getKey(), e.getValue().asString()));
                    m.setDimensions(dims);
                    return m;
                }).all();
    }

    @Override
    public Mono<RunMeasure.Series> findMeasureSeries(Tenant tenant, String jobId, String name, Instant from, Instant to, int limit) {
        String sql = "select run_id, max(at) as at, max(unit) as unit,"
                + " case when max(unit) in (" + ADDITIVE + ") then sum(value) else avg(value) end as value"
                + " from s_system.run_metric where tenant_id = :tenant_id and job_id = :job_id and name = :name"
                + (from == null ? "" : " and at >= :from") + (to == null ? "" : " and at <= :to")
                + " group by run_id order by max(at) desc, run_id limit :limit";
        DatabaseClient.GenericExecuteSpec spec = this.databaseClient.sql(sql)
                .bind("tenant_id", tenant.getId()).bind("job_id", jobId).bind("name", name).bind("limit", limit);
        if (from != null) {
            spec = spec.bind("from", from.atOffset(ZoneOffset.UTC));
        }
        if (to != null) {
            spec = spec.bind("to", to.atOffset(ZoneOffset.UTC));
        }
        return spec.map((row, meta) -> new Object[]{row.get("run_id", String.class), row.get("at", java.time.OffsetDateTime.class).toInstant(),
                        row.get("value", Double.class), row.get("unit", String.class)})
                .all().collectList().map(rows -> {
                    RunMeasure.Series series = new RunMeasure.Series();
                    series.setName(name);
                    java.util.Collections.reverse(rows);
                    for (Object[] r : rows) {
                        series.setUnit((String) r[3]);
                        series.getPoints().add(new RunMeasure.Point((String) r[0], (Instant) r[1], (Double) r[2]));
                    }
                    return series;
                });
    }

    @Override
    public Mono<RunMeasure.Names> findMeasureNames(Tenant tenant, String jobId) {
        return this.databaseClient.sql("""
                        select name, max(unit) as unit, max(at) as last_at, count(distinct run_id) as runs
                        from s_system.run_metric where tenant_id = :tenant_id and job_id = :job_id
                        group by name order by name limit 500
                        """)
                .bind("tenant_id", tenant.getId()).bind("job_id", jobId)
                .map((row, meta) -> new RunMeasure.Name(row.get("name", String.class), row.get("unit", String.class),
                        row.get("last_at", java.time.OffsetDateTime.class).toInstant(), row.get("runs", Long.class)))
                .all().collectList().map(RunMeasure.Names::new);
    }

    @Override
    public Mono<Long> purgeMeasuresBefore(Instant before) {
        return this.databaseClient.sql("delete from s_system.run_metric where at < :before")
                .bind("before", before.atOffset(ZoneOffset.UTC)).fetch().rowsUpdated();
    }

    @Override
    public Mono<Long> deleteForJobs(Tenant tenant, Collection<String> jobIds) {
        if (jobIds == null || jobIds.isEmpty()) {
            return Mono.just(0L);
        }
        return deleteBoth("tenant_id = :tenant_id and job_id in (:job_ids)",
                spec -> spec.bind("tenant_id", tenant.getId()).bind("job_ids", List.copyOf(jobIds)));
    }

    @Override
    public Mono<Long> deleteForRun(Tenant tenant, String runId) {
        return deleteBoth("tenant_id = :tenant_id and run_id = :run_id",
                spec -> spec.bind("tenant_id", tenant.getId()).bind("run_id", runId));
    }

    @Override
    public Mono<Long> deleteForTenant(Tenant tenant) {
        return deleteBoth("tenant_id = :tenant_id", spec -> spec.bind("tenant_id", tenant.getId()));
    }

    private Mono<Long> deleteBoth(String where, UnaryOperator<DatabaseClient.GenericExecuteSpec> binder) {
        return binder.apply(this.databaseClient.sql("delete from s_system.run_log where " + where)).fetch().rowsUpdated()
                .flatMap(logs -> binder.apply(this.databaseClient.sql("delete from s_system.run_report where " + where))
                        .fetch().rowsUpdated().map(reports -> logs + reports))
                .flatMap(rows -> binder.apply(this.databaseClient.sql("delete from s_system.run_metric where " + where))
                        .fetch().rowsUpdated().map(measures -> rows + measures));
    }

    @Override
    public Mono<Long> purgeBefore(Instant before) {
        return this.databaseClient.sql("delete from s_system.run_log where created < :before")
                .bind("before", before.atOffset(ZoneOffset.UTC)).fetch().rowsUpdated()
                .flatMap(logs -> this.databaseClient.sql("delete from s_system.run_report where created < :before")
                        .bind("before", before.atOffset(ZoneOffset.UTC)).fetch().rowsUpdated()
                        .map(reports -> logs + reports));
    }
}

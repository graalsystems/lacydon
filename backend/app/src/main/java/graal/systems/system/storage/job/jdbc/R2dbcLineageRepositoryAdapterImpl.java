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
import graal.systems.system.LineageDataset;
import graal.systems.system.LineageGraph;
import graal.systems.system.RunQuality;
import graal.systems.system.adapter.LineageRepositoryAdapter;
import io.r2dbc.spi.Row;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/**
 * Le lignage et la qualité dans {@code s_system} (changelog {@code job-updates-l07-donnees}) :
 * {@code lineage_event} garde l'événement OpenLineage tel que le run l'a émis ; {@code lineage_edge},
 * {@code lineage_column} et {@code lineage_dataset} en sont la projection interrogeable. Un run
 * rejoué REMPLACE sa projection (supprimer puis réécrire, dans une transaction).
 */
@Service
public class R2dbcLineageRepositoryAdapterImpl implements LineageRepositoryAdapter {

    private static final TypeReference<List<LineageDataset.Field>> FIELDS = new TypeReference<>() {
    };
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };

    private final DatabaseClient databaseClient;
    private final ObjectMapper objectMapper;
    private final TransactionalOperator transactionalOperator;

    @Autowired
    public R2dbcLineageRepositoryAdapterImpl(DatabaseClient databaseClient, ObjectMapper objectMapper,
                                             org.springframework.transaction.ReactiveTransactionManager transactionManager) {
        this.databaseClient = databaseClient;
        this.objectMapper = objectMapper;
        this.transactionalOperator = TransactionalOperator.create(transactionManager);
    }

    private static OffsetDateTime utc(Instant value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(Row row, String column) {
        OffsetDateTime value = row.get(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    @Override
    public Mono<Void> saveEvent(Tenant tenant, String id, String projectId, String jobId, String runId, String eventType,
                                Instant eventTime, String producer, String payload) {
        return this.databaseClient.sql("""
                        insert into s_system.lineage_event(id, tenant_id, project_id, job_id, run_id, event_type, event_time, producer, payload)
                        values (:id, :tenant_id, :project_id, :job_id, :run_id, :event_type, :event_time, :producer, :payload)
                        on conflict (id) do nothing
                        """)
                .bind("id", id)
                .bind("tenant_id", tenant.getId())
                .bind("project_id", fromOrEmpty(projectId, String.class))
                .bind("job_id", fromOrEmpty(jobId, String.class))
                .bind("run_id", runId)
                .bind("event_type", eventType)
                .bind("event_time", utc(eventTime))
                .bind("producer", fromOrEmpty(producer, String.class))
                .bind("payload", payload)
                .then();
    }

    @Override
    public Mono<Void> saveRunLineage(Tenant tenant, String projectId, String jobId, String jobName, String runId, Instant at,
                                     List<DatasetUse> datasets, List<ColumnUse> columns) {
        Mono<Void> clear = this.databaseClient.sql("delete from s_system.lineage_edge where tenant_id = :tenant_id and run_id = :run_id")
                .bind("tenant_id", tenant.getId()).bind("run_id", runId).then()
                .then(this.databaseClient.sql("delete from s_system.lineage_column where tenant_id = :tenant_id and run_id = :run_id")
                        .bind("tenant_id", tenant.getId()).bind("run_id", runId).then());
        Mono<Void> edges = Flux.fromIterable(datasets).concatMap(d -> this.databaseClient.sql("""
                        insert into s_system.lineage_edge(tenant_id, run_id, job_id, project_id, job_name, direction, namespace, name, event_time)
                        values (:tenant_id, :run_id, :job_id, :project_id, :job_name, :direction, :namespace, :name, :event_time)
                        """)
                .bind("tenant_id", tenant.getId()).bind("run_id", runId)
                .bind("job_id", fromOrEmpty(jobId, String.class)).bind("project_id", fromOrEmpty(projectId, String.class))
                .bind("job_name", fromOrEmpty(jobName, String.class)).bind("direction", d.direction())
                .bind("namespace", d.namespace()).bind("name", d.name()).bind("event_time", utc(at))
                .then()
                .then(this.databaseClient.sql("""
                                insert into s_system.lineage_dataset(tenant_id, namespace, name, fields, last_run_id, last_job_id, last_project_id, last_seen)
                                values (:tenant_id, :namespace, :name, :fields, :run_id, :job_id, :project_id, :last_seen)
                                on conflict (tenant_id, namespace, name) do update set
                                    fields = coalesce(excluded.fields, s_system.lineage_dataset.fields),
                                    last_run_id = excluded.last_run_id, last_job_id = excluded.last_job_id,
                                    last_project_id = excluded.last_project_id, last_seen = excluded.last_seen
                                """)
                        .bind("tenant_id", tenant.getId()).bind("namespace", d.namespace()).bind("name", d.name())
                        .bind("fields", fromOrEmpty(d.fields() == null || d.fields().isEmpty() ? null : this.objectMapper.writeValueAsString(d.fields()), String.class))
                        .bind("run_id", runId).bind("job_id", fromOrEmpty(jobId, String.class))
                        .bind("project_id", fromOrEmpty(projectId, String.class)).bind("last_seen", utc(at))
                        .then())).then();
        Mono<Void> cols = Flux.fromIterable(columns).concatMap(c -> this.databaseClient.sql("""
                        insert into s_system.lineage_column(tenant_id, run_id, out_namespace, out_name, out_field, in_namespace, in_name, in_field, transformation)
                        values (:tenant_id, :run_id, :out_namespace, :out_name, :out_field, :in_namespace, :in_name, :in_field, :transformation)
                        """)
                .bind("tenant_id", tenant.getId()).bind("run_id", runId)
                .bind("out_namespace", c.outNamespace()).bind("out_name", c.outName()).bind("out_field", c.outField())
                .bind("in_namespace", c.inNamespace()).bind("in_name", c.inName()).bind("in_field", c.inField())
                .bind("transformation", fromOrEmpty(c.transformation(), String.class))
                .then()).then();
        return clear.then(edges).then(cols).as(this.transactionalOperator::transactional);
    }

    @Override
    public Mono<Void> saveQuality(Tenant tenant, RunQuality q) {
        return this.databaseClient.sql("""
                        insert into s_system.run_quality(run_id, tenant_id, project_id, job_id, status, report, created)
                        values (:run_id, :tenant_id, :project_id, :job_id, :status, :report, :created)
                        on conflict (run_id) do update set status = excluded.status, report = excluded.report, created = excluded.created
                        """)
                .bind("run_id", q.getRunId()).bind("tenant_id", tenant.getId())
                .bind("project_id", fromOrEmpty(q.getProjectId(), String.class)).bind("job_id", fromOrEmpty(q.getJobId(), String.class))
                .bind("status", q.getStatus()).bind("report", this.objectMapper.writeValueAsString(q.getReport()))
                .bind("created", utc(q.getCreated()))
                .then();
    }

    @Override
    public Mono<Void> markOutputsQuality(Tenant tenant, String runId, String status) {
        return this.databaseClient.sql("""
                        update s_system.lineage_dataset d set quality_status = :status
                        where d.tenant_id = :tenant_id and exists (select 1 from s_system.lineage_edge e
                            where e.tenant_id = d.tenant_id and e.run_id = :run_id and e.direction = 'out'
                              and e.namespace = d.namespace and e.name = d.name)
                        """)
                .bind("status", status).bind("tenant_id", tenant.getId()).bind("run_id", runId)
                .then();
    }

    @Override
    public Flux<Map<String, Object>> findRunEvents(Tenant tenant, String runId) {
        return this.databaseClient.sql("select payload from s_system.lineage_event where tenant_id = :tenant_id and run_id = :run_id order by event_time, id")
                .bind("tenant_id", tenant.getId()).bind("run_id", runId)
                .map((row, meta) -> this.objectMapper.readValue(row.get("payload", String.class), MAP))
                .all();
    }

    @Override
    public Mono<RunQuality> findQuality(Tenant tenant, String runId) {
        return this.databaseClient.sql("select * from s_system.run_quality where tenant_id = :tenant_id and run_id = :run_id")
                .bind("tenant_id", tenant.getId()).bind("run_id", runId)
                .map((row, meta) -> {
                    RunQuality q = new RunQuality();
                    q.setRunId(row.get("run_id", String.class));
                    q.setJobId(row.get("job_id", String.class));
                    q.setProjectId(row.get("project_id", String.class));
                    q.setStatus(row.get("status", String.class));
                    q.setReport(this.objectMapper.readValue(row.get("report", String.class), MAP));
                    q.setCreated(instant(row, "created"));
                    return q;
                })
                .one();
    }

    private LineageDataset dataset(Row row) {
        LineageDataset d = new LineageDataset();
        d.setNamespace(row.get("namespace", String.class));
        d.setName(row.get("name", String.class));
        String fields = row.get("fields", String.class);
        d.setFields(fields == null ? new ArrayList<>() : this.objectMapper.readValue(fields, FIELDS));
        d.setLastRunId(row.get("last_run_id", String.class));
        d.setLastJobId(row.get("last_job_id", String.class));
        d.setLastProjectId(row.get("last_project_id", String.class));
        d.setQualityStatus(row.get("quality_status", String.class));
        d.setLastSeen(instant(row, "last_seen"));
        return d;
    }

    @Override
    public Flux<LineageDataset> findDatasets(Tenant tenant, String search, int limit) {
        String pattern = search == null || search.isBlank() ? "%" : "%" + search.strip().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        return this.databaseClient.sql("""
                        select * from s_system.lineage_dataset where tenant_id = :tenant_id
                          and (name ilike :pattern or namespace ilike :pattern or coalesce(fields, '') ilike :pattern)
                        order by last_seen desc, namespace, name limit :limit
                        """)
                .bind("tenant_id", tenant.getId()).bind("pattern", pattern).bind("limit", limit)
                .map((row, meta) -> dataset(row))
                .all();
    }

    @Override
    public Mono<LineageDataset> findDataset(Tenant tenant, String namespace, String name) {
        return this.databaseClient.sql("select * from s_system.lineage_dataset where tenant_id = :tenant_id and namespace = :namespace and name = :name")
                .bind("tenant_id", tenant.getId()).bind("namespace", namespace).bind("name", name)
                .map((row, meta) -> dataset(row))
                .one();
    }

    static String datasetId(String namespace, String name) {
        return "dataset:" + namespace + "|" + name;
    }

    @Override
    public Flux<LineageGraph.Edge> findEdges(Tenant tenant, String namespace, String name) {
        return this.databaseClient.sql("""
                        select distinct job_id, direction, namespace, name from s_system.lineage_edge
                        where tenant_id = :tenant_id and namespace = :namespace and name = :name and job_id is not null
                        """)
                .bind("tenant_id", tenant.getId()).bind("namespace", namespace).bind("name", name)
                .map((row, meta) -> edge(row))
                .all();
    }

    @Override
    public Flux<LineageGraph.Edge> findJobEdges(Tenant tenant, String jobId) {
        return this.databaseClient.sql("""
                        select distinct job_id, direction, namespace, name from s_system.lineage_edge
                        where tenant_id = :tenant_id and job_id = :job_id
                        """)
                .bind("tenant_id", tenant.getId()).bind("job_id", jobId)
                .map((row, meta) -> edge(row))
                .all();
    }

    private static LineageGraph.Edge edge(Row row) {
        String dataset = datasetId(row.get("namespace", String.class), row.get("name", String.class));
        String job = "job:" + row.get("job_id", String.class);
        return "in".equals(row.get("direction", String.class)) ? new LineageGraph.Edge(dataset, job) : new LineageGraph.Edge(job, dataset);
    }

    @Override
    public Mono<LineageGraph.Node> findJobNode(Tenant tenant, String jobId) {
        return this.databaseClient.sql("""
                        select job_id, job_name, project_id from s_system.lineage_edge
                        where tenant_id = :tenant_id and job_id = :job_id order by event_time desc limit 1
                        """)
                .bind("tenant_id", tenant.getId()).bind("job_id", jobId)
                .map((row, meta) -> new LineageGraph.Node("job:" + jobId, "job", null,
                        row.get("job_name", String.class), row.get("project_id", String.class), null))
                .one();
    }

    @Override
    public Flux<LineageGraph.ColumnEdge> findColumns(Tenant tenant, List<String> datasetIds) {
        if (datasetIds.isEmpty()) {
            return Flux.empty();
        }
        // Le lignage colonne du DERNIER run qui a ÉCRIT chaque jeu (ses lectures ultérieures n'y changent rien).
        return this.databaseClient.sql("""
                        select c.* from s_system.lineage_column c
                        where c.tenant_id = :tenant_id and c.run_id = (
                            select e.run_id from s_system.lineage_edge e
                            where e.tenant_id = c.tenant_id and e.direction = 'out'
                              and e.namespace = c.out_namespace and e.name = c.out_name
                            order by e.event_time desc limit 1)
                        """)
                .bind("tenant_id", tenant.getId())
                .map((row, meta) -> new LineageGraph.ColumnEdge(
                        datasetId(row.get("in_namespace", String.class), row.get("in_name", String.class)), row.get("in_field", String.class),
                        datasetId(row.get("out_namespace", String.class), row.get("out_name", String.class)), row.get("out_field", String.class),
                        row.get("transformation", String.class)))
                .all()
                .filter(e -> datasetIds.contains(e.getToDataset()));
    }
}

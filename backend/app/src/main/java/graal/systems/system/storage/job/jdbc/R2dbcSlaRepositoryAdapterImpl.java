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

import graal.systems.system.adapter.SlaRepositoryAdapter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

/**
 * Lectures du suivi de service (lot L5, 2026-10-21). Les noms de table et de colonne viennent de
 * {@link SlaRepositoryAdapter.Kind} (constantes), jamais d'une entrée. Une fenêtre est bornée à {@link #MAX_RUNS} runs terminés
 * (les plus récents) : le p95 d'une fenêtre de 30 jours n'a pas besoin de plus, et la requête reste
 * bornée pour un job qui tourne à la minute.
 */
@Service
public class R2dbcSlaRepositoryAdapterImpl implements SlaRepositoryAdapter {

    static final int MAX_RUNS = 10_000;
    static final String ACTIVE = "('pending', 'starting', 'running', 'started')";

    private final DatabaseClient databaseClient;

    @Autowired
    public R2dbcSlaRepositoryAdapterImpl(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    @Override
    public Mono<Window> window(String tenantId, Kind kind, String targetId, Instant since) {
        String table = "s_system." + kind.runTable;
        Mono<List<graal.systems.system.FinishedRun>> finished = this.databaseClient
                .sql("select lower(status) as status, cast(extract(epoch from (updated - created)) as double precision) as seconds from "
                        + table + " where tenant_id = :tenant_id and " + kind.idColumn + " = :id and lower(status) in ('complete', 'failed')"
                        + " and updated >= :since order by updated desc limit " + MAX_RUNS)
                .bind("tenant_id", tenantId)
                .bind("id", targetId)
                .bind("since", since)
                .map(row -> new graal.systems.system.FinishedRun("failed".equals(row.get("status", String.class)),
                        row.get("seconds", Double.class) == null ? 0d : row.get("seconds", Double.class)))
                .all()
                .collectList();
        Mono<Window> aggregates = this.databaseClient
                .sql("select max(updated) filter (where lower(status) = 'complete') as last_success,"
                        + " min(created) filter (where lower(status) in " + ACTIVE + ") as active_since,"
                        + " (select lower(l.status) from " + table + " l where l.tenant_id = :tenant_id and l." + kind.idColumn + " = :id"
                        + "   and lower(l.status) in ('complete', 'failed') order by l.updated desc limit 1) as last_status"
                        + " from " + table + " where tenant_id = :tenant_id and " + kind.idColumn + " = :id")
                .bind("tenant_id", tenantId)
                .bind("id", targetId)
                .map(row -> {
                    String last = row.get("last_status", String.class);
                    return new Window(List.of(), row.get("last_success", Instant.class),
                            last == null ? null : "failed".equals(last), row.get("active_since", Instant.class));
                })
                .one()
                .defaultIfEmpty(new Window(List.of(), null, null, null));
        return Mono.zip(finished, aggregates)
                .map(t -> new Window(t.getT1(), t.getT2().lastSuccessAt(), t.getT2().lastFinishedFailed(), t.getT2().activeSince()));
    }

    @Override
    public Flux<Target> findTargetsWithSla() {
        return Flux.concat(
                this.databaseClient.sql("select tenant_id, id from s_system.job where sla is not null")
                        .map(row -> new Target(row.get("tenant_id", String.class), Kind.JOB, row.get("id", String.class))).all(),
                this.databaseClient.sql("select tenant_id, id from s_system.workflow where sla is not null")
                        .map(row -> new Target(row.get("tenant_id", String.class), Kind.WORKFLOW, row.get("id", String.class))).all());
    }

    @Override
    public Flux<OpenAlert> findOpenAlerts(String tenantId, Kind kind, String targetId) {
        return this.databaseClient
                .sql("select alert_type, opened_at from s_system.sla_alert where tenant_id = :tenant_id and kind = :kind and target_id = :id")
                .bind("tenant_id", tenantId)
                .bind("kind", kind.name())
                .bind("id", targetId)
                .map(row -> new OpenAlert(row.get("alert_type", String.class), row.get("opened_at", Instant.class)))
                .all();
    }

    @Override
    public Mono<Boolean> openAlert(String tenantId, Kind kind, String targetId, String type, Instant now) {
        return this.databaseClient
                .sql("insert into s_system.sla_alert (tenant_id, kind, target_id, alert_type, opened_at)"
                        + " values (:tenant_id, :kind, :id, :type, :now) on conflict do nothing")
                .bind("tenant_id", tenantId)
                .bind("kind", kind.name())
                .bind("id", targetId)
                .bind("type", type)
                .bind("now", now)
                .fetch().rowsUpdated()
                .map(rows -> rows == 1L);
    }

    @Override
    public Mono<Boolean> closeAlert(String tenantId, Kind kind, String targetId, String type) {
        return this.databaseClient
                .sql("delete from s_system.sla_alert where tenant_id = :tenant_id and kind = :kind and target_id = :id and alert_type = :type")
                .bind("tenant_id", tenantId)
                .bind("kind", kind.name())
                .bind("id", targetId)
                .bind("type", type)
                .fetch().rowsUpdated()
                .map(rows -> rows > 0L);
    }

    @Override
    public Flux<LastSuccess> findLastSuccessByJob(int limit) {
        return this.databaseClient
                .sql("select r.tenant_id as tenant_id, j.project_id as project_id, r.job_id as job_id, max(r.updated) as at"
                        + " from s_system.run r join s_system.job j on j.id = r.job_id and j.tenant_id = r.tenant_id"
                        + " where lower(r.status) = 'complete' group by r.tenant_id, j.project_id, r.job_id order by max(r.updated) desc limit :limit")
                .bind("limit", limit)
                .map(row -> new LastSuccess(row.get("tenant_id", String.class), row.get("project_id", String.class),
                        row.get("job_id", String.class), row.get("at", Instant.class)))
                .all();
    }
}

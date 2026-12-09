// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.storage.job.jdbc;

import graal.systems.system.PlannedJob;
import graal.systems.system.adapter.JobScheduleRepositoryAdapter;
import io.r2dbc.spi.Row;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.function.Function;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/**
 * {@code s_system.job_schedule} (R2.3, ADR 0018). La réservation des échéances dues est la seule
 * opération qui compte : {@code FOR UPDATE SKIP LOCKED} dans une transaction, pour qu'aucune
 * échéance ne soit déclenchée deux fois, même avec plusieurs répliques de graal-api.
 */
@Service
public class R2dbcJobScheduleRepositoryAdapterImpl implements JobScheduleRepositoryAdapter {

    private final DatabaseClient databaseClient;
    private final TransactionalOperator transactionalOperator;

    @Autowired
    public R2dbcJobScheduleRepositoryAdapterImpl(DatabaseClient databaseClient, ReactiveTransactionManager transactionManager) {
        this.databaseClient = databaseClient;
        this.transactionalOperator = TransactionalOperator.create(transactionManager);
    }

    private static PlannedJob map(Row row) {
        return new PlannedJob(row.get("tenant_id", String.class), row.get("job_id", String.class),
                row.get("cron", String.class), row.get("timezone", String.class),
                row.get("infrastructure_id", String.class), row.get("device_id", String.class),
                row.get("next_fire_at", OffsetDateTime.class).toInstant(),
                row.get("kind", String.class), row.get("catch_up", String.class));
    }

    /**
     * Un {@code Instant} lié TEL QUEL part sans fuseau, et PostgreSQL l'interprète dans celui de la
     * SESSION : une échéance revenait décalée de 2 h (mesuré le 2026-09-30, fuseau Europe/Paris).
     * Un {@code OffsetDateTime} en UTC porte son décalage : l'aller-retour est exact.
     */
    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    @Override
    public Mono<Void> save(PlannedJob planned) {
        return this.databaseClient.sql("insert into s_system.job_schedule"
                        + " (tenant_id, job_id, cron, timezone, infrastructure_id, device_id, next_fire_at, updated, kind, catch_up)"
                        + " values (:tenant_id, :job_id, :cron, :timezone, :infrastructure_id, :device_id, :next_fire_at, :updated, :kind, :catch_up)"
                        + " on conflict (tenant_id, job_id) do update set cron = excluded.cron, timezone = excluded.timezone,"
                        + " infrastructure_id = excluded.infrastructure_id, device_id = excluded.device_id,"
                        + " next_fire_at = excluded.next_fire_at, updated = excluded.updated,"
                        + " kind = excluded.kind, catch_up = excluded.catch_up")
                .bind("kind", planned.kind())
                .bind("catch_up", planned.catchUp())
                .bind("tenant_id", planned.tenantId())
                .bind("job_id", planned.jobId())
                .bind("cron", planned.cron())
                .bind("timezone", planned.timezone())
                .bind("infrastructure_id", fromOrEmpty(planned.infrastructureId(), String.class))
                .bind("device_id", fromOrEmpty(planned.deviceId(), String.class))
                .bind("next_fire_at", utc(planned.nextFireAt()))
                .bind("updated", utc(Instant.now()))
                .then();
    }

    @Override
    public Mono<Void> delete(String tenantId, String jobId) {
        return this.databaseClient.sql("delete from s_system.job_schedule where tenant_id = :tenant_id and job_id = :job_id")
                .bind("tenant_id", tenantId)
                .bind("job_id", jobId)
                .then();
    }

    @Override
    public Mono<PlannedJob> find(String tenantId, String jobId) {
        return this.databaseClient.sql("select * from s_system.job_schedule where tenant_id = :tenant_id and job_id = :job_id")
                .bind("tenant_id", tenantId)
                .bind("job_id", jobId)
                .map((row, meta) -> map(row))
                .one();
    }

    @Override
    public Flux<PlannedJob> claimDue(Instant now, int limit, Function<PlannedJob, Optional<Instant>> next) {
        Flux<PlannedJob> claim = this.databaseClient.sql("select * from s_system.job_schedule where next_fire_at <= :now"
                        + " order by next_fire_at limit :limit for update skip locked")
                .bind("now", utc(now))
                .bind("limit", limit)
                .map((row, meta) -> map(row))
                .all()
                // collectList AVANT d'écrire : on ne mélange pas la lecture du curseur et les UPDATE
                // sur la même connexion de la transaction.
                .collectList()
                .flatMapMany(Flux::fromIterable)
                .concatMap(due -> next.apply(due)
                        .map(following -> this.databaseClient.sql("update s_system.job_schedule"
                                        + " set next_fire_at = :next, last_fired_at = :now, updated = :now"
                                        + " where tenant_id = :tenant_id and job_id = :job_id")
                                .bind("next", utc(following))
                                .bind("now", utc(now))
                                .bind("tenant_id", due.tenantId())
                                .bind("job_id", due.jobId())
                                .then())
                        .orElseGet(() -> delete(due.tenantId(), due.jobId()))
                        .thenReturn(due));
        return this.transactionalOperator.transactional(claim);
    }
}

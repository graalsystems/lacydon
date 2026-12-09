// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.storage.job.jdbc;

import graal.systems.core.Tenant;
import graal.systems.system.Backfill;
import graal.systems.system.BackfillItem;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.BackfillRepositoryAdapter;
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
import java.util.List;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/**
 * {@code s_system.backfill} et {@code s_system.backfill_item} (2026-10-06, changelog
 * {@code job-updates-1.10-rattrapage-backfill}). Comme {@link R2dbcJobScheduleRepositoryAdapterImpl} :
 * toute réservation est un {@code FOR UPDATE SKIP LOCKED} dans une transaction, et les dates sont liées
 * en {@code OffsetDateTime} UTC (un {@code Instant} nu est interprété dans le fuseau de la session).
 */
@Service
public class R2dbcBackfillRepositoryAdapterImpl implements BackfillRepositoryAdapter {

    private static final String COUNTS = """
            select b.*,
                   count(i.*) as total,
                   count(*) filter (where i.status = 'pending') as n_pending,
                   count(*) filter (where i.status = 'launched') as n_launched,
                   count(*) filter (where i.status = 'succeeded') as n_succeeded,
                   count(*) filter (where i.status = 'failed') as n_failed,
                   count(*) filter (where i.status = 'cancelled') as n_cancelled
            from s_system.backfill b left join s_system.backfill_item i on i.backfill_id = b.id
            """;

    private final DatabaseClient databaseClient;
    private final TransactionalOperator transactionalOperator;

    @Autowired
    public R2dbcBackfillRepositoryAdapterImpl(DatabaseClient databaseClient, ReactiveTransactionManager transactionManager) {
        this.databaseClient = databaseClient;
        this.transactionalOperator = TransactionalOperator.create(transactionManager);
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(Row row, String column) {
        OffsetDateTime value = row.get(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static int count(Row row, String column) {
        Number value = row.get(column, Number.class);
        return value == null ? 0 : value.intValue();
    }

    private static Backfill backfill(Row row) {
        Backfill b = new Backfill();
        b.setId(row.get("id", String.class));
        b.setKind(row.get("kind", String.class));
        b.setTargetId(row.get("target_id", String.class));
        b.setStart(instant(row, "start_at"));
        b.setEnd(instant(row, "end_at"));
        b.setInfrastructureId(row.get("infrastructure_id", String.class));
        b.setDeviceId(row.get("device_id", String.class));
        b.setMaxParallel(row.get("max_parallel", Integer.class));
        b.setStatus(row.get("status", String.class));
        b.setCreatedBy(row.get("created_by", String.class));
        b.setCreated(instant(row, "created"));
        b.setUpdated(instant(row, "updated"));
        b.setTotal(count(row, "total"));
        b.setPending(count(row, "n_pending"));
        b.setLaunched(count(row, "n_launched"));
        b.setSucceeded(count(row, "n_succeeded"));
        b.setFailed(count(row, "n_failed"));
        b.setCancelled(count(row, "n_cancelled"));
        return b;
    }

    private static BackfillItem item(Row row) {
        return new BackfillItem(row.get("backfill_id", String.class), row.get("tenant_id", String.class),
                row.get("kind", String.class), row.get("target_id", String.class), instant(row, "logical_date"),
                row.get("status", String.class), row.get("run_id", String.class),
                row.get("infrastructure_id", String.class), row.get("device_id", String.class));
    }

    /** Une violation de l'index unique {@code backfill_item_target_date_unique} : un autre backfill tient la date. */
    static boolean isOverlap(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof io.r2dbc.spi.R2dbcException r2dbc && "23505".equals(r2dbc.getSqlState())) {
                return true;
            }
            if (t.getMessage() != null && t.getMessage().contains("backfill_item_target_date_unique")) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Mono<Backfill> create(Tenant tenant, Backfill backfill, List<Instant> logicalDates) {
        Mono<Void> head = this.databaseClient.sql("insert into s_system.backfill (id, tenant_id, kind, target_id, start_at, end_at,"
                        + " infrastructure_id, device_id, max_parallel, status, created_by, created, updated)"
                        + " values (:id, :tenant_id, :kind, :target_id, :start_at, :end_at, :infrastructure_id, :device_id,"
                        + " :max_parallel, :status, :created_by, :created, :updated)")
                .bind("id", backfill.getId())
                .bind("tenant_id", tenant.getId())
                .bind("kind", backfill.getKind())
                .bind("target_id", backfill.getTargetId())
                .bind("start_at", utc(backfill.getStart()))
                .bind("end_at", utc(backfill.getEnd()))
                .bind("infrastructure_id", fromOrEmpty(backfill.getInfrastructureId(), String.class))
                .bind("device_id", fromOrEmpty(backfill.getDeviceId(), String.class))
                .bind("max_parallel", backfill.getMaxParallel())
                .bind("status", Backfill.RUNNING)
                .bind("created_by", fromOrEmpty(backfill.getCreatedBy(), String.class))
                .bind("created", utc(backfill.getCreated()))
                .bind("updated", utc(backfill.getUpdated()))
                .then();
        Mono<Void> items = Flux.fromIterable(logicalDates)
                .concatMap(date -> this.databaseClient.sql("insert into s_system.backfill_item (backfill_id, tenant_id, kind,"
                                + " target_id, logical_date, status, updated)"
                                + " values (:backfill_id, :tenant_id, :kind, :target_id, :logical_date, 'pending', :updated)")
                        .bind("backfill_id", backfill.getId())
                        .bind("tenant_id", tenant.getId())
                        .bind("kind", backfill.getKind())
                        .bind("target_id", backfill.getTargetId())
                        .bind("logical_date", utc(date))
                        .bind("updated", utc(backfill.getUpdated()))
                        .then())
                .then();
        return this.transactionalOperator.transactional(head.then(items))
                .onErrorMap(R2dbcBackfillRepositoryAdapterImpl::isOverlap,
                        e -> StandardErrorCodes.BACKFILL_OVERLAP.wrapAsException(backfill.getKind()))
                .then(find(tenant, backfill.getKind(), backfill.getTargetId(), backfill.getId()));
    }

    @Override
    public Mono<Backfill> find(Tenant tenant, String kind, String targetId, String id) {
        return this.databaseClient.sql(COUNTS + " where b.tenant_id = :tenant_id and b.kind = :kind"
                        + " and b.target_id = :target_id and b.id = :id group by b.id")
                .bind("tenant_id", tenant.getId())
                .bind("kind", kind)
                .bind("target_id", targetId)
                .bind("id", id)
                .map((row, meta) -> backfill(row))
                .one();
    }

    @Override
    public Flux<Backfill> list(Tenant tenant, String kind, String targetId, int limit) {
        return this.databaseClient.sql(COUNTS + " where b.tenant_id = :tenant_id and b.kind = :kind"
                        + " and b.target_id = :target_id group by b.id order by b.created desc limit :limit")
                .bind("tenant_id", tenant.getId())
                .bind("kind", kind)
                .bind("target_id", targetId)
                .bind("limit", limit)
                .map((row, meta) -> backfill(row))
                .all();
    }

    @Override
    public Flux<BackfillItem> cancel(Tenant tenant, String kind, String targetId, String id, Instant now) {
        Flux<BackfillItem> cancel = this.databaseClient.sql("update s_system.backfill set status = 'cancelled', updated = :now"
                        + " where tenant_id = :tenant_id and kind = :kind and target_id = :target_id and id = :id and status = 'running'")
                .bind("now", utc(now))
                .bind("tenant_id", tenant.getId())
                .bind("kind", kind)
                .bind("target_id", targetId)
                .bind("id", id)
                .fetch().rowsUpdated()
                .flatMapMany(rows -> rows == 0 ? Flux.<BackfillItem>empty()
                        : this.databaseClient.sql("update s_system.backfill_item set status = 'cancelled', updated = :now"
                                        + " where backfill_id = :id and status = 'pending'")
                                .bind("now", utc(now))
                                .bind("id", id)
                                .then()
                                .thenMany(this.databaseClient.sql("select i.*, b.infrastructure_id, b.device_id"
                                                + " from s_system.backfill_item i join s_system.backfill b on b.id = i.backfill_id"
                                                + " where i.backfill_id = :id and i.status = 'launched'")
                                        .bind("id", id)
                                        .map((row, meta) -> item(row))
                                        .all()));
        return this.transactionalOperator.transactional(cancel.collectList()).flatMapMany(Flux::fromIterable);
    }

    @Override
    public Flux<BackfillItem> claimLaunchable(int limit, Instant now) {
        // Par backfill, les dates en attente les plus anciennes, au plus (parallélisme - dates en cours).
        // Le verrou porte sur les lignes de backfill_item (FOR UPDATE OF i) : une autre réplique qui calcule
        // le même candidat le saute, et ne prend pas le suivant à sa place (rang > parallélisme restant).
        // `i.status = 'pending'` est REDIT hors de la CTE : la CTE lit l'instantané d'avant, alors que la
        // condition de la requête externe est réévaluée sur la ligne verrouillée (EvalPlanQual).
        Flux<BackfillItem> claim = this.databaseClient.sql("""
                        with candidates as (
                            select i.backfill_id, i.logical_date,
                                   row_number() over (partition by i.backfill_id order by i.logical_date) as rn,
                                   b.max_parallel,
                                   (select count(*) from s_system.backfill_item j
                                     where j.backfill_id = i.backfill_id and j.status = 'launched') as active
                            from s_system.backfill_item i join s_system.backfill b on b.id = i.backfill_id
                            where i.status = 'pending' and b.status = 'running')
                        select i.*, b.infrastructure_id, b.device_id
                        from s_system.backfill_item i
                        join candidates c on c.backfill_id = i.backfill_id and c.logical_date = i.logical_date
                        join s_system.backfill b on b.id = i.backfill_id
                        where c.rn <= c.max_parallel - c.active
                          and i.status = 'pending'
                        order by i.logical_date
                        limit :limit
                        for update of i skip locked
                        """)
                .bind("limit", limit)
                .map((row, meta) -> item(row))
                .all()
                .collectList()
                .flatMapMany(Flux::fromIterable)
                .concatMap(item -> this.databaseClient.sql("update s_system.backfill_item set status = 'launched', updated = :now"
                                + " where backfill_id = :backfill_id and logical_date = :logical_date and status = 'pending'")
                        .bind("now", utc(now))
                        .bind("backfill_id", item.backfillId())
                        .bind("logical_date", utc(item.logicalDate()))
                        .fetch().rowsUpdated()
                        // Une date qu'une autre réplique a déjà prise n'est PAS rendue (0 ligne mise à jour).
                        // Avant (relevé par BackfillOnPostgresTest en CI, 2026-10-19) : l'élément était rendu
                        // `launched` quoi qu'il arrive, et la même date partait deux fois.
                        .filter(updated -> updated == 1)
                        .map(updated -> new BackfillItem(item.backfillId(), item.tenantId(), item.kind(), item.targetId(),
                                item.logicalDate(), BackfillItem.LAUNCHED, null, item.infrastructureId(), item.deviceId())));
        return this.transactionalOperator.transactional(claim.collectList()).flatMapMany(Flux::fromIterable);
    }

    private Mono<Void> setStatus(BackfillItem item, String status, String runId, String error, Instant now) {
        return this.databaseClient.sql("update s_system.backfill_item set status = :status, run_id = coalesce(:run_id, run_id),"
                        + " error = :error, updated = :now where backfill_id = :backfill_id and logical_date = :logical_date")
                .bind("status", status)
                .bind("run_id", fromOrEmpty(runId, String.class))
                .bind("error", fromOrEmpty(error, String.class))
                .bind("now", utc(now))
                .bind("backfill_id", item.backfillId())
                .bind("logical_date", utc(item.logicalDate()))
                .then();
    }

    @Override
    public Mono<Void> markLaunched(BackfillItem item, String runId, Instant now) {
        return setStatus(item, BackfillItem.LAUNCHED, runId, null, now);
    }

    @Override
    public Mono<Void> markPending(BackfillItem item, Instant now) {
        // Seulement si personne ne l'a annulée entre-temps.
        return this.databaseClient.sql("update s_system.backfill_item set status = 'pending', updated = :now"
                        + " where backfill_id = :backfill_id and logical_date = :logical_date and status = 'launched' and run_id is null")
                .bind("now", utc(now))
                .bind("backfill_id", item.backfillId())
                .bind("logical_date", utc(item.logicalDate()))
                .then();
    }

    @Override
    public Mono<Void> markFinished(BackfillItem item, String status, String error, Instant now) {
        return setStatus(item, status, null, error, now);
    }

    @Override
    public Flux<BackfillItem> launched(int limit) {
        return this.databaseClient.sql("select i.*, b.infrastructure_id, b.device_id"
                        + " from s_system.backfill_item i join s_system.backfill b on b.id = i.backfill_id"
                        + " where i.status = 'launched' and i.run_id is not null order by i.updated limit :limit")
                .bind("limit", limit)
                .map((row, meta) -> item(row))
                .all();
    }

    @Override
    public Mono<Void> completeFinished(Instant now) {
        // Une date réservée dont le run n'a jamais été noté (graal-api arrêté entre la réservation et le
        // lancement) bloquerait son backfill : au-delà de 10 minutes, elle est perdue, pas rejouée — au
        // plus une fois, comme le planificateur.
        Mono<Void> lost = this.databaseClient.sql("update s_system.backfill_item set status = 'failed',"
                        + " error = 'lost: no run recorded after its reservation', updated = :now"
                        + " where status = 'launched' and run_id is null and updated < :limit")
                .bind("now", utc(now))
                .bind("limit", utc(now.minusSeconds(600)))
                .then();
        return lost.then(this.databaseClient.sql("update s_system.backfill b set status = 'complete', updated = :now"
                        + " where b.status = 'running' and not exists (select 1 from s_system.backfill_item i"
                        + " where i.backfill_id = b.id and i.status in ('pending', 'launched'))")
                .bind("now", utc(now))
                .then());
    }
}

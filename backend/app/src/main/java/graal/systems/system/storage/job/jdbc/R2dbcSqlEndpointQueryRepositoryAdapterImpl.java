package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.adapter.SqlEndpointQueryRepositoryAdapter;
import io.r2dbc.spi.Readable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

/** {@code s_system.lake_sql_query} (ADR 0139). */
@Service
public class R2dbcSqlEndpointQueryRepositoryAdapterImpl implements SqlEndpointQueryRepositoryAdapter {

    private static final String COLUMNS = "reservation, tenant_id, user_id, warehouse_id, query_id, next_path, started, seen";

    private final DatabaseClient databaseClient;
    private final TransactionalOperator transaction;

    @Autowired
    public R2dbcSqlEndpointQueryRepositoryAdapterImpl(DatabaseClient databaseClient, ReactiveTransactionManager transactionManager) {
        this.databaseClient = databaseClient;
        this.transaction = TransactionalOperator.create(transactionManager);
    }

    @Override
    public Mono<Boolean> reserve(Running running, Instant alive, int perUser, int perOrganization) {
        // One reservation at a time for an organization: two counts taken at once would both see the last free place.
        Mono<Long> lock = this.databaseClient.sql("select pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .bind("key", "lake_sql_query:" + running.tenantId())
                .fetch().rowsUpdated().defaultIfEmpty(0L);
        Mono<Long> insert = this.databaseClient.sql("""
                        insert into s_system.lake_sql_query (reservation, tenant_id, user_id, warehouse_id, started, seen)
                        select :reservation, :tenant, :user, :warehouse, :started, :seen
                        where (select count(*) from s_system.lake_sql_query
                               where tenant_id = :tenant and finished is null and seen > :alive) < :perOrganization
                          and (select count(*) from s_system.lake_sql_query
                               where tenant_id = :tenant and user_id = :user and finished is null and seen > :alive) < :perUser
                        """)
                .bind("reservation", running.reservation())
                .bind("tenant", running.tenantId())
                .bind("user", running.userId())
                .bind("warehouse", running.warehouseId())
                .bind("started", running.started())
                .bind("seen", running.seen())
                .bind("alive", alive)
                .bind("perOrganization", perOrganization)
                .bind("perUser", perUser)
                .fetch().rowsUpdated();
        return this.transaction.transactional(lock.then(insert)).map(rows -> rows == 1);
    }

    @Override
    public Mono<Void> started(String reservation, String queryId, String nextPath) {
        DatabaseClient.GenericExecuteSpec spec = this.databaseClient
                .sql("update s_system.lake_sql_query set query_id = :query, next_path = :path where reservation = :reservation")
                .bind("query", queryId)
                .bind("reservation", reservation);
        return nullable(spec, "path", nextPath).then();
    }

    @Override
    public Mono<Void> seen(String reservation, String nextPath, Instant now) {
        DatabaseClient.GenericExecuteSpec spec = this.databaseClient
                .sql("update s_system.lake_sql_query set next_path = :path, seen = :now where reservation = :reservation "
                        + "and finished is null")
                .bind("now", now)
                .bind("reservation", reservation);
        return nullable(spec, "path", nextPath).then();
    }

    @Override
    public Mono<Boolean> finished(String reservation, Instant now) {
        return end(reservation, null, now);
    }

    @Override
    public Mono<Boolean> answeredLast(String reservation, String lastPage, Instant now) {
        return end(reservation, lastPage, now);
    }

    /** A finished row keeps a path only when it is that of the last page: nothing else is ever served of it again. */
    private Mono<Boolean> end(String reservation, String lastPage, Instant now) {
        DatabaseClient.GenericExecuteSpec spec = this.databaseClient
                .sql("update s_system.lake_sql_query set finished = :now, next_path = :path where reservation = :reservation "
                        + "and finished is null")
                .bind("now", now)
                .bind("reservation", reservation);
        return nullable(spec, "path", lastPage).fetch().rowsUpdated().map(rows -> rows == 1);
    }

    @Override
    public Mono<Running> find(String tenantId, String userId, String queryId, String lastPage, Instant since) {
        return this.databaseClient.sql("select " + COLUMNS + " from s_system.lake_sql_query "
                        + "where tenant_id = :tenant and user_id = :user and query_id = :query "
                        + "and (finished is null or (finished > :since and next_path = :path)) order by started desc limit 1")
                .bind("since", since)
                .bind("path", lastPage)
                .bind("tenant", tenantId)
                .bind("user", userId)
                .bind("query", queryId)
                .map((row, metadata) -> read(row))
                .one();
    }

    @Override
    public Flux<Running> expire(Instant idle, Instant tooOld, Instant now) {
        // The old values are returned (the path to cancel), through the row as it was before the update.
        return this.databaseClient.sql("""
                        with old as (select reservation, tenant_id, user_id, warehouse_id, query_id, next_path, started, seen
                                     from s_system.lake_sql_query
                                     where finished is null and (seen < :idle or started < :tooOld)
                                     for update skip locked)
                        update s_system.lake_sql_query q set finished = :now, next_path = null
                        from old where q.reservation = old.reservation
                        returning old.reservation, old.tenant_id, old.user_id, old.warehouse_id, old.query_id,
                                  old.next_path, old.started, old.seen
                        """)
                .bind("idle", idle)
                .bind("tooOld", tooOld)
                .bind("now", now)
                .map((row, metadata) -> read(row))
                .all();
    }

    @Override
    public Mono<Void> purge(Instant before) {
        return this.databaseClient.sql("delete from s_system.lake_sql_query where finished < :before")
                .bind("before", before)
                .then();
    }

    private static DatabaseClient.GenericExecuteSpec nullable(DatabaseClient.GenericExecuteSpec spec, String name, String value) {
        return value == null ? spec.bindNull(name, String.class) : spec.bind(name, value);
    }

    private static Running read(Readable row) {
        return new Running(row.get("reservation", String.class), row.get("tenant_id", String.class),
                row.get("user_id", String.class), row.get("warehouse_id", String.class), row.get("query_id", String.class),
                row.get("next_path", String.class), row.get("started", Instant.class), row.get("seen", Instant.class));
    }
}

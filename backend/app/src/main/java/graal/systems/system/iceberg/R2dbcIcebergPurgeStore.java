package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.r2dbc.spi.Row;
import org.apache.commons.lang3.StringUtils;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/** {@link IcebergPurgeStore} sur PostgreSQL (changelog {@code job-updates-2026-11-12-iceberg-table-purge}). */
public class R2dbcIcebergPurgeStore implements IcebergPurgeStore {

    /** Un message d'erreur gardé en base : la fin d'une exception, jamais une clé (le SDK ne les met pas dans ses messages). */
    static final int MAX_ERROR = 1000;

    private final DatabaseClient db;

    public R2dbcIcebergPurgeStore(DatabaseClient db) {
        this.db = db;
    }

    @Override
    public Mono<String> enqueue(String tenantId, String table, String metadataLocation, String location, String requestedBy, Instant now) {
        String id = UUID.randomUUID().toString();
        return this.db.sql("""
                        insert into s_system.iceberg_table_purge
                               (id, tenant_id, table_name, metadata_location, table_location, requested_by, requested_at,
                                status, attempts, next_attempt_at, deleted_objects, skipped_objects)
                        values (:id, :tenant_id, :table_name, :metadata_location, :table_location, :requested_by, :now,
                                'pending', 0, :now, 0, 0)
                        """)
                .bind("id", id)
                .bind("tenant_id", tenantId)
                .bind("table_name", table)
                .bind("metadata_location", metadataLocation)
                .bind("table_location", location)
                .bind("requested_by", fromOrEmpty(StringUtils.left(requestedBy, 255), String.class))
                .bind("now", utc(now))
                .fetch().rowsUpdated()
                .thenReturn(id);
    }

    @Override
    public Mono<Purge> claim(Instant now, Duration lease) {
        return this.db.sql("""
                        update s_system.iceberg_table_purge p
                           set lease_until = :lease_until, attempts = p.attempts + 1
                         where p.id = (
                               select c.id from s_system.iceberg_table_purge c
                                where c.status = 'pending' and c.next_attempt_at <= :now
                                  and (c.lease_until is null or c.lease_until < :now)
                                  and not exists (select 1 from s_system.iceberg_table_purge o
                                                   where o.tenant_id = c.tenant_id and o.status = 'pending'
                                                     and o.id <> c.id and o.lease_until >= :now)
                                order by c.requested_at, c.id
                                limit 1
                                for update of c skip locked)
                        returning p.id, p.tenant_id, p.table_name, p.metadata_location, p.table_location, p.requested_by,
                                  p.requested_at, p.attempts
                        """)
                .bind("lease_until", utc(now.plus(lease)))
                .bind("now", utc(now))
                .map((row, meta) -> new Purge(row.get("id", String.class), row.get("tenant_id", String.class),
                        row.get("table_name", String.class), row.get("metadata_location", String.class),
                        row.get("table_location", String.class), row.get("requested_by", String.class),
                        instant(row, "requested_at"), row.get("attempts", Integer.class) == null ? 0 : row.get("attempts", Integer.class)))
                .one();
    }

    @Override
    public Mono<Void> renew(String id, Instant now, Duration lease, long deletedObjects) {
        return this.db.sql("""
                        update s_system.iceberg_table_purge set lease_until = :lease_until, deleted_objects = :deleted
                         where id = :id and status = 'pending'
                        """)
                .bind("lease_until", utc(now.plus(lease)))
                .bind("deleted", deletedObjects)
                .bind("id", id)
                .fetch().rowsUpdated().then();
    }

    @Override
    public Mono<Void> complete(String id, Instant now, long deletedObjects, long skippedObjects) {
        return this.db.sql("""
                        update s_system.iceberg_table_purge
                           set status = 'done', lease_until = null, done_at = :now, deleted_objects = :deleted,
                               skipped_objects = :skipped, last_error = null
                         where id = :id
                        """)
                .bind("now", utc(now))
                .bind("deleted", deletedObjects)
                .bind("skipped", skippedObjects)
                .bind("id", id)
                .fetch().rowsUpdated().then();
    }

    @Override
    public Mono<Void> fail(String id, Instant now, Instant nextAttemptAt, String error, boolean terminal) {
        return this.db.sql("""
                        update s_system.iceberg_table_purge
                           set status = :status, lease_until = null, next_attempt_at = :next, last_error = :error,
                               done_at = :done_at
                         where id = :id
                        """)
                .bind("status", terminal ? "failed" : "pending")
                .bind("next", utc(nextAttemptAt))
                .bind("error", fromOrEmpty(StringUtils.right(StringUtils.defaultString(error), MAX_ERROR), String.class))
                .bind("done_at", fromOrEmpty(terminal ? utc(now) : null, OffsetDateTime.class))
                .bind("id", id)
                .fetch().rowsUpdated().then();
    }

    static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(Row row, String column) {
        OffsetDateTime value = row.get(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}

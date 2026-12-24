package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.catalog.TableMaintenance;
import io.r2dbc.spi.Readable;
import org.apache.commons.lang3.StringUtils;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static graal.systems.system.iceberg.R2dbcIcebergPurgeStore.utc;
import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/** {@link IcebergMaintenanceStore} on PostgreSQL (changelog {@code job-updates-2026-12-24-iceberg-table-maintenance}). */
public class R2dbcIcebergMaintenanceStore implements IcebergMaintenanceStore {

    static final int MAX_ERROR = 1000;

    private static final String COLUMNS = "id, tenant_id, table_name, operations, done_operations, retention_days, "
            + "merge_below_mb, state, requested_by, requested_at, started_at, finished_at, waiting_engine, takeovers, holder, "
            + "before_data_files, before_total_bytes, before_snapshots, after_data_files, after_total_bytes, after_snapshots, last_error";

    private final DatabaseClient db;

    public R2dbcIcebergMaintenanceStore(DatabaseClient db) {
        this.db = db;
    }

    @Override
    public Mono<TableMaintenance> insert(String tenantId, String table, List<TableMaintenance.Operation> operations, int retentionDays,
                                         Integer mergeBelowMb, String requestedBy, Instant now) {
        return this.db.sql("insert into s_system.iceberg_table_maintenance (id, tenant_id, table_name, operations, retention_days, "
                        + "merge_below_mb, state, requested_by, requested_at, next_attempt_at, waiting_engine, takeovers) "
                        + "values (:id, :tenant_id, :table_name, :operations, :retention, :size, 'queued', :by, :now, :now, false, 0) "
                        + "returning " + COLUMNS)
                .bind("id", UUID.randomUUID().toString())
                .bind("tenant_id", tenantId)
                .bind("table_name", table)
                .bind("operations", join(operations))
                .bind("retention", retentionDays)
                .bind("size", fromOrEmpty(mergeBelowMb, Integer.class))
                .bind("by", fromOrEmpty(StringUtils.left(requestedBy, 255), String.class))
                .bind("now", utc(now))
                .map(row -> view(row))
                .one()
                // the partial unique index: one queued or running request per table
                .onErrorResume(DataIntegrityViolationException.class, e -> Mono.empty());
    }

    @Override
    public Flux<TableMaintenance> latest(String tenantId, String table, int limit) {
        return this.db.sql("select " + COLUMNS + " from s_system.iceberg_table_maintenance "
                        + "where tenant_id = :tenant_id and table_name = :table_name order by requested_at desc, id limit :limit")
                .bind("tenant_id", tenantId)
                .bind("table_name", table)
                .bind("limit", limit)
                .map(row -> view(row))
                .all();
    }

    @Override
    public Mono<TableMaintenance> find(String tenantId, String table, String id) {
        return this.db.sql("select " + COLUMNS + " from s_system.iceberg_table_maintenance "
                        + "where id = :id and tenant_id = :tenant_id and table_name = :table_name")
                .bind("id", id)
                .bind("tenant_id", tenantId)
                .bind("table_name", table)
                .map(row -> view(row))
                .one();
    }

    @Override
    public Mono<TableMaintenance> cancel(String tenantId, String table, String id, Instant now) {
        return this.db.sql("update s_system.iceberg_table_maintenance set state = 'cancelled', finished_at = :now, "
                        + "waiting_engine = false, holder = null, lease_until = null "
                        + "where id = :id and tenant_id = :tenant_id and table_name = :table_name and state = 'queued' "
                        + "and (lease_until is null or lease_until < :now) returning " + COLUMNS)
                .bind("now", utc(now))
                .bind("id", id)
                .bind("tenant_id", tenantId)
                .bind("table_name", table)
                .map(row -> view(row))
                .one();
    }

    @Override
    public Mono<Job> claim(Instant now, Duration lease) {
        return this.db.sql("update s_system.iceberg_table_maintenance m set lease_until = :lease_until, holder = :holder, "
                        + "takeovers = m.takeovers + (case when m.state = 'running' then 1 else 0 end) "
                        + "where m.id = (select c.id from s_system.iceberg_table_maintenance c "
                        + "  where c.state in ('queued', 'running') and c.next_attempt_at <= :now "
                        + "    and (c.lease_until is null or c.lease_until < :now) "
                        + "    and not exists (select 1 from s_system.iceberg_table_maintenance o where o.tenant_id = c.tenant_id "
                        + "      and o.id <> c.id and o.state in ('queued', 'running') and o.lease_until >= :now) "
                        + "  order by c.next_attempt_at, c.requested_at, c.id limit 1 for update of c skip locked) "
                        + "returning " + COLUMNS)
                .bind("lease_until", utc(now.plus(lease)))
                .bind("holder", UUID.randomUUID().toString())
                .bind("now", utc(now))
                .map(row -> job(row))
                .one();
    }

    @Override
    public Mono<Boolean> start(Job job, Instant now) {
        return own(this.db.sql("update s_system.iceberg_table_maintenance set state = 'running', waiting_engine = false, "
                        + "started_at = coalesce(started_at, :now) where id = :id and holder = :holder and state in ('queued', 'running')")
                .bind("now", utc(now)), job);
    }

    @Override
    public Mono<Boolean> renew(Job job, Instant now, Duration lease) {
        return own(this.db.sql("update s_system.iceberg_table_maintenance set lease_until = :lease_until "
                        + "where id = :id and holder = :holder and state in ('queued', 'running')")
                .bind("lease_until", utc(now.plus(lease))), job);
    }

    @Override
    public Mono<Void> before(Job job, TableMaintenance.Measure measure) {
        return own(this.db.sql("update s_system.iceberg_table_maintenance set before_data_files = :files, "
                        + "before_total_bytes = :bytes, before_snapshots = :snapshots where id = :id and holder = :holder")
                .bind("files", measure.dataFiles())
                .bind("bytes", measure.totalSizeBytes())
                .bind("snapshots", measure.snapshots()), job).then();
    }

    @Override
    public Mono<Void> done(Job job, Set<TableMaintenance.Operation> done) {
        return own(this.db.sql("update s_system.iceberg_table_maintenance set done_operations = :done "
                        + "where id = :id and holder = :holder")
                .bind("done", join(done)), job).then();
    }

    @Override
    public Mono<Void> postpone(Job job, Instant nextAttemptAt) {
        return own(this.db.sql("update s_system.iceberg_table_maintenance set state = 'queued', waiting_engine = true, "
                        + "next_attempt_at = :next, lease_until = null, holder = null where id = :id and holder = :holder")
                .bind("next", utc(nextAttemptAt)), job).then();
    }

    @Override
    public Mono<Void> succeed(Job job, Instant now, TableMaintenance.Measure after) {
        return own(this.db.sql("update s_system.iceberg_table_maintenance set state = 'succeeded', finished_at = :now, "
                        + "after_data_files = :files, after_total_bytes = :bytes, after_snapshots = :snapshots, lease_until = null, "
                        + "holder = null, waiting_engine = false, last_error = null where id = :id and holder = :holder")
                .bind("now", utc(now))
                .bind("files", after.dataFiles())
                .bind("bytes", after.totalSizeBytes())
                .bind("snapshots", after.snapshots()), job).then();
    }

    @Override
    public Mono<Void> fail(Job job, Instant now, String error) {
        return own(this.db.sql("update s_system.iceberg_table_maintenance set state = 'failed', finished_at = :now, "
                        + "last_error = :error, lease_until = null, holder = null, waiting_engine = false "
                        + "where id = :id and holder = :holder")
                .bind("now", utc(now))
                .bind("error", StringUtils.left(StringUtils.defaultString(error), MAX_ERROR)), job).then();
    }

    @Override
    public Mono<Long> purgeFinished(Instant finishedBefore) {
        return this.db.sql("delete from s_system.iceberg_table_maintenance "
                        + "where state in ('succeeded', 'failed', 'cancelled') and finished_at < :before")
                .bind("before", utc(finishedBefore))
                .fetch().rowsUpdated();
    }

    @Override
    public Mono<Long> forgetTenant(String tenantId) {
        return this.db.sql("delete from s_system.iceberg_table_maintenance where tenant_id = :tenant_id")
                .bind("tenant_id", tenantId)
                .fetch().rowsUpdated();
    }

    private static Mono<Boolean> own(DatabaseClient.GenericExecuteSpec spec, Job job) {
        return spec.bind("id", job.id()).bind("holder", job.holder()).fetch().rowsUpdated().map(n -> n > 0);
    }

    private static String join(java.util.Collection<TableMaintenance.Operation> operations) {
        return operations.stream().map(TableMaintenance.Operation::value).collect(Collectors.joining(","));
    }

    private static List<TableMaintenance.Operation> split(String value) {
        List<TableMaintenance.Operation> operations = new ArrayList<>();
        for (String name : StringUtils.split(StringUtils.defaultString(value), ',')) {
            TableMaintenance.Operation operation = TableMaintenance.Operation.of(name);
            if (operation != null) {
                operations.add(operation);
            }
        }
        return operations;
    }

    private static Job job(Readable row) {
        Set<TableMaintenance.Operation> done = EnumSet.noneOf(TableMaintenance.Operation.class);
        done.addAll(split(row.get("done_operations", String.class)));
        return new Job(row.get("id", String.class), row.get("tenant_id", String.class), row.get("table_name", String.class),
                split(row.get("operations", String.class)), done, row.get("retention_days", Integer.class),
                row.get("merge_below_mb", Integer.class), instant(row, "requested_at"), instant(row, "started_at") != null,
                measure(row, "before"), row.get("takeovers", Integer.class), row.get("holder", String.class));
    }

    private static TableMaintenance view(Readable row) {
        Instant started = instant(row, "started_at");
        Instant finished = instant(row, "finished_at");
        return new TableMaintenance(row.get("id", String.class), split(row.get("operations", String.class)),
                row.get("retention_days", Integer.class), row.get("merge_below_mb", Integer.class),
                TableMaintenance.State.valueOf(row.get("state", String.class).toUpperCase(java.util.Locale.ROOT)),
                row.get("requested_by", String.class), instant(row, "requested_at"), started, finished,
                started == null || finished == null ? null : Duration.between(started, finished).toMillis(),
                Boolean.TRUE.equals(row.get("waiting_engine", Boolean.class)) ? Boolean.TRUE : null,
                measure(row, "before"), measure(row, "after"), row.get("last_error", String.class));
    }

    private static TableMaintenance.Measure measure(Readable row, String prefix) {
        Long files = row.get(prefix + "_data_files", Long.class);
        return files == null ? null : TableMaintenance.Measure.of(files, row.get(prefix + "_total_bytes", Long.class),
                row.get(prefix + "_snapshots", Long.class));
    }

    private static Instant instant(Readable row, String column) {
        OffsetDateTime value = row.get(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}

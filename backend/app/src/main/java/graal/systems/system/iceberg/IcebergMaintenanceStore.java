package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.catalog.TableMaintenance;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * The queue and history of table maintenance (ADR 0135): {@code s_system.iceberg_table_maintenance}. At most one
 * queued or running row per table. A worker owns a row through a lease; every write it makes names the
 * {@code holder} it claimed with, so that a worker whose row was taken over changes nothing.
 */
public interface IcebergMaintenanceStore {

    /** A request to work on. {@code done}: operations already finished by a previous worker. */
    record Job(String id, String tenantId, String table, List<TableMaintenance.Operation> operations,
               Set<TableMaintenance.Operation> done, int retentionDays, Integer mergeBelowMb, Instant requestedAt,
               boolean started, TableMaintenance.Measure before, int takeovers, String holder) {
    }

    /** Queues a request; empty if the table already has a queued or running one. */
    Mono<TableMaintenance> insert(String tenantId, String table, List<TableMaintenance.Operation> operations, int retentionDays,
                                  Integer mergeBelowMb, String requestedBy, Instant now);

    Flux<TableMaintenance> latest(String tenantId, String table, int limit);

    Mono<TableMaintenance> find(String tenantId, String table, String id);

    /** {@code queued} and held by nobody, to {@code cancelled}; empty otherwise. */
    Mono<TableMaintenance> cancel(String tenantId, String table, String id, Instant now);

    /**
     * Takes the oldest due request (queued, or running whose lease expired) of a tenant that no worker is serving.
     * Empty: nothing to do.
     */
    Mono<Job> claim(Instant now, Duration lease);

    /** An engine was found: {@code running}. False if the row is no longer this holder's. */
    Mono<Boolean> start(Job job, Instant now);

    /** Extends the lease. False if the row is no longer this holder's. */
    Mono<Boolean> renew(Job job, Instant now, Duration lease);

    Mono<Void> before(Job job, TableMaintenance.Measure measure);

    Mono<Void> done(Job job, Set<TableMaintenance.Operation> done);

    /** Back to {@code queued}, to look for an engine again at {@code nextAttemptAt}. */
    Mono<Void> postpone(Job job, Instant nextAttemptAt);

    Mono<Void> succeed(Job job, Instant now, TableMaintenance.Measure after);

    Mono<Void> fail(Job job, Instant now, String error);

    /** Deletes the requests finished before {@code finishedBefore}; a queued or running one is never deleted. */
    Mono<Long> purgeFinished(Instant finishedBefore);

    /** Deletes every request of a tenant, whatever its state (a worker on one of them loses it). */
    Mono<Long> forgetTenant(String tenantId);
}

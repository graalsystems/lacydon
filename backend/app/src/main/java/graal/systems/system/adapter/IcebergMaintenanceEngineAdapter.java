package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableMaintenance;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * Outbound port (ADR 0135): the tenant's dedicated Trino, under the engine's write account, as far as table
 * maintenance needs it.
 */
public interface IcebergMaintenanceEngineAdapter {

    /** Is there a lake that a dedicated engine can write to on this platform? */
    boolean supported();

    /** The id of the tenant's RUNNING dedicated Trino; empty if none. Never starts one. */
    Mono<String> runningEngine(Tenant tenant);

    Mono<TableMaintenance.Measure> measure(Tenant tenant, String engineId, String table, Duration timeout);

    /**
     * One table procedure. {@code mergeBelowMb} only for {@code optimize}, {@code retentionDays} only for the
     * destructive ones.
     */
    Mono<Void> execute(Tenant tenant, String engineId, String table, TableMaintenance.Operation operation, int retentionDays,
                       Integer mergeBelowMb, Duration timeout);

    /** Another writer committed first: the operation can be run again. */
    class CommitConflict extends RuntimeException {
        public CommitConflict(String message) {
            super(message);
        }
    }

    /** The engine cannot be reached or is starting: nothing was done, the request can wait. */
    class EngineUnavailable extends RuntimeException {
        public EngineUnavailable(String message) {
            super(message);
        }
    }

    /** No SQL engine module: nothing is supported, the routes answer 501 and the loop does not start. */
    IcebergMaintenanceEngineAdapter ABSENT = new IcebergMaintenanceEngineAdapter() {
        @Override
        public boolean supported() {
            return false;
        }

        @Override
        public Mono<String> runningEngine(Tenant tenant) {
            return Mono.empty();
        }

        @Override
        public Mono<TableMaintenance.Measure> measure(Tenant tenant, String engineId, String table, Duration timeout) {
            return Mono.error(new EngineUnavailable("no SQL engine module"));
        }

        @Override
        public Mono<Void> execute(Tenant tenant, String engineId, String table, TableMaintenance.Operation operation,
                                  int retentionDays, Integer mergeBelowMb, Duration timeout) {
            return Mono.error(new EngineUnavailable("no SQL engine module"));
        }
    };
}

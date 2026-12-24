package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.NothingWrittenException;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableMaintenance;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.IcebergMaintenanceEngineAdapter;
import graal.systems.system.port.TableMaintenanceInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/** {@link TableMaintenanceInputPort}: validation and the queue; the work is {@link IcebergMaintenanceWorker}'s. */
@Slf4j
public class IcebergMaintenances implements TableMaintenanceInputPort {

    /** Removing orphan files younger than that can destroy the files of a write in progress: never less. */
    static final int MIN_RETENTION_DAYS = 7;
    static final int MAX_RETENTION_DAYS = 3650;
    static final int MAX_MERGE_BELOW_MB = 1024;
    static final int MAX_LATEST = 100;

    private final IcebergMaintenanceStore store;
    private final IcebergMaintenanceEngineAdapter engine;
    private final IcebergMaintenanceSettings settings;

    public IcebergMaintenances(IcebergMaintenanceStore store, IcebergMaintenanceEngineAdapter engine,
                               IcebergMaintenanceSettings settings) {
        this.store = store;
        this.engine = engine;
        this.settings = settings;
    }

    private Mono<Void> available() {
        return Mono.defer(() -> this.settings.enabled() && this.engine.supported() ? Mono.empty()
                : Mono.error(new FeatureDisabledException("iceberg.maintenance")));
    }

    private static RuntimeException invalid(String message) {
        return StandardErrorCodes.INVALID_DEFINITION.wrapAsException(message);
    }

    /** The asked operations, once each, in the order they run. */
    static List<TableMaintenance.Operation> operations(TableMaintenance.Request request) {
        if (request == null || request.operations() == null || request.operations().isEmpty()) {
            throw invalid("operations: at least one of optimize, expire_snapshots, remove_orphan_files");
        }
        Set<TableMaintenance.Operation> operations = EnumSet.noneOf(TableMaintenance.Operation.class);
        for (String name : request.operations()) {
            TableMaintenance.Operation operation = TableMaintenance.Operation.of(name);
            if (operation == null) {
                throw invalid("operations: one of optimize, expire_snapshots, remove_orphan_files, not "
                        + StringUtils.abbreviate(String.valueOf(name), 60));
            }
            operations.add(operation);
        }
        return new ArrayList<>(operations);
    }

    @Override
    public Mono<TableMaintenance> enqueue(Tenant tenant, String table, TableMaintenance.Request request, String requestedBy) {
        return available().then(Mono.defer(() -> {
            List<TableMaintenance.Operation> operations = operations(request);
            int retention = request.retentionDays() == null ? MIN_RETENTION_DAYS : request.retentionDays();
            if (retention < MIN_RETENTION_DAYS || retention > MAX_RETENTION_DAYS) {
                throw invalid("retention_days: " + MIN_RETENTION_DAYS + " to " + MAX_RETENTION_DAYS);
            }
            Integer size = request.mergeBelowMb();
            if (size != null && (size < 1 || size > MAX_MERGE_BELOW_MB)) {
                throw invalid("merge_below_mb: 1 to " + MAX_MERGE_BELOW_MB);
            }
            return this.store.insert(tenant.getId(), table, operations, retention, size, requestedBy, Instant.now())
                    .switchIfEmpty(Mono.error(() -> StandardErrorCodes.TABLE_MAINTENANCE_ACTIVE.conflict(table)))
                    .doOnNext(m -> log.info("Table maintenance: {} of tenant {} queued ({}, {}, requested by {})", table,
                            tenant.getId(), m.id(), operations, requestedBy));
        }));
    }

    @Override
    public Flux<TableMaintenance> latest(Tenant tenant, String table, int limit) {
        return available().thenMany(Flux.defer(() -> this.store.latest(tenant.getId(), table, Math.min(Math.max(limit, 1), MAX_LATEST))));
    }

    @Override
    public Mono<TableMaintenance> find(Tenant tenant, String table, String id) {
        return available().then(Mono.defer(() -> this.store.find(tenant.getId(), table, id)));
    }

    /** Not behind the switch: the history of a deleted tenant goes even while the function is off. */
    @Override
    public Mono<Void> forgetTenant(String tenantId) {
        return this.store.forgetTenant(tenantId).then();
    }

    @Override
    public Mono<TableMaintenance> cancel(Tenant tenant, String table, String id) {
        return available().then(Mono.defer(() -> this.store.cancel(tenant.getId(), table, id, Instant.now())
                .switchIfEmpty(Mono.defer(() -> this.store.find(tenant.getId(), table, id)
                        .flatMap(m -> Mono.<TableMaintenance>error(StandardErrorCodes.TABLE_MAINTENANCE_STARTED.conflict(m.state().value())))
                        .switchIfEmpty(Mono.error(() -> new NothingWrittenException(
                                StandardErrorCodes.TABLE_MAINTENANCE_NOT_FOUND.getError(id))))))));
    }
}

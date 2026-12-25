package graal.systems.meta.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Database;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.Layer;
import graal.systems.core.NothingWrittenException;
import graal.systems.core.Table;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.catalog.TablePreview;
import graal.systems.core.catalog.TableSnapshot;
import graal.systems.core.catalog.TableStatistics;
import graal.systems.meta.StandardErrorCodes;
import graal.systems.meta.adapter.TablePreviewAdapter;
import graal.systems.meta.adapter.TechnicalCatalogAdapter;
import graal.systems.meta.port.TableInsightsInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * What the ENGINE knows about a catalog table (2026-10-19): its history (Iceberg snapshots), its
 * statistics (Iceberg metadata), a preview of its rows (platform Trino), its usages
 * (declared, 501 until the Trino event listener).
 *
 * <p>Permission: {@code /catalog/read} on the layer, rechecked here (the handler already obtained it by
 * reading the table); the preview ALSO requires {@code /datawarehouse/read} on the trino warehouse, checked by
 * {@code system}'s query port under the caller's identity. The statistics return the counters to any
 * catalog reader, but the min and max of the columns (VALUES of the table) only to whoever has this
 * same permission (security review of 2026-10-20); otherwise they are absent.</p>
 *
 * <p>The table must carry an engine reference — set by the synchronization, never by a client
 * ({@link CatalogGovernance}) — in the TENANT's namespace; otherwise 400 {@code TABLE_WITHOUT_ENGINE}.
 * The engine no longer knows it: 404.</p>
 */
@Service
public class TableInsightsManager implements TableInsightsInputPort {

    static final int MAX_SNAPSHOTS = 500;
    static final int MAX_PREVIEW = 100;

    private final ObjectProvider<TechnicalCatalogAdapter> technical;
    private final ObjectProvider<TablePreviewAdapter> previews;
    private final RbacService rbacService;

    public TableInsightsManager(ObjectProvider<TechnicalCatalogAdapter> technical, ObjectProvider<TablePreviewAdapter> previews,
                                RbacService rbacService) {
        this.technical = technical;
        this.previews = previews;
        this.rbacService = rbacService;
    }

    private TechnicalCatalogAdapter technical() {
        return this.technical.getIfAvailable(() -> TechnicalCatalogAdapter.NONE);
    }

    /** The engine reference of the table, in the tenant's namespace; the explicit error otherwise. */
    private Mono<TableEngine> engine(Tenant tenant, Layer layer, Database database, Table table) {
        return onTable(tenant, layer, database, table, Mono.defer(() -> {
            TableEngine engine = table.getEngine();
            if (engine == null) {
                return Mono.error(StandardErrorCodes.TABLE_WITHOUT_ENGINE.wrapAsException(table.getTechnicalName()));
            }
            TechnicalCatalogAdapter tech = technical();
            if (!tech.enabled()) {
                return Mono.error(new FeatureDisabledException("iceberg"));
            }
            if (!java.util.Objects.equals(engine.namespace(), tech.namespace(tenant))
                    || !java.util.Objects.equals(engine.catalog(), tech.engineCatalog())) {
                // a reference outside the tenant's namespace, or from a catalog other than the platform's,
                // is never read (defense in depth; the catalog checked since 2026-10-20)
                return Mono.error(StandardErrorCodes.TABLE_WITHOUT_ENGINE.wrapAsException(table.getTechnicalName()));
            }
            return Mono.just(engine);
        }));
    }

    /** {@code /catalog/read} on the table, its database, its layer or the tenant (ADR 0131). */
    private <T> Mono<T> onTable(Tenant tenant, Layer layer, Database database, Table table, Mono<T> work) {
        return this.rbacService.grantedResources(tenant, CommonActions.CATALOG, CommonActions.CATALOG_READ)
                .flatMap(granted -> granted.covers(layer.getId(), database.getId(), table.getId()) ? work
                        : this.rbacService.doIfPermission(tenant, CommonActions.CATALOG, layer.getId(), CommonActions.CATALOG_READ,
                        Mono.empty()));
    }

    private static NothingWrittenException gone(Table table) {
        return new NothingWrittenException(StandardErrorCodes.TABLE_NOT_FOUND.getError(table.getTechnicalName()));
    }

    @Override
    public Flux<TableSnapshot> snapshots(Tenant tenant, Layer layer, Database database, Table table, int limit) {
        int bounded = Math.min(Math.max(limit, 1), MAX_SNAPSHOTS);
        return engine(tenant, layer, database, table).flatMapMany(engine -> technical().loadTable(tenant, engine.namespace(), engine.name())
                .switchIfEmpty(Mono.error(() -> gone(table)))
                .thenMany(technical().snapshots(tenant, engine.namespace(), engine.name(), bounded)));
    }

    @Override
    public Mono<TableStatistics> statistics(Tenant tenant, Layer layer, Database database, Table table) {
        return engine(tenant, layer, database, table).flatMap(engine -> technical().statistics(tenant, engine.namespace(), engine.name())
                .switchIfEmpty(Mono.error(() -> gone(table)))
                .flatMap(stats -> boundsAllowed(tenant)
                        .flatMap(allowed -> allowed ? visibleTo(tenant, engine, stats) : Mono.just(stats.withoutBounds()))));
    }

    /** The access rules of the table (ADR 0136); closed by default, like {@link #boundsAllowed}. */
    private Mono<TableStatistics> visibleTo(Tenant tenant, TableEngine engine, TableStatistics stats) {
        TablePreviewAdapter adapter = this.previews.getObject();
        return Mono.defer(() -> adapter.visibleTo(tenant, engine, stats))
                .defaultIfEmpty(stats.withoutBounds())
                .onErrorResume(e -> Mono.just(stats.withoutBounds()));
    }

    /**
     * The permission to see the min/max bounds = that of the preview, under the caller's identity. Closed by
     * default: no preview adapter, no trino warehouse, or an error while checking it → no bounds.
     */
    private Mono<Boolean> boundsAllowed(Tenant tenant) {
        TablePreviewAdapter adapter = this.previews.getIfAvailable();
        if (adapter == null) {
            return Mono.just(false);
        }
        return Mono.defer(() -> adapter.allowsPreview(tenant))
                .defaultIfEmpty(false)
                .onErrorResume(e -> Mono.just(false));
    }

    @Override
    public Mono<TablePreview> preview(Tenant tenant, Layer layer, Database database, Table table, int limit) {
        int bounded = Math.min(Math.max(limit, 1), MAX_PREVIEW);
        return engine(tenant, layer, database, table).flatMap(engine -> {
            TablePreviewAdapter adapter = this.previews.getIfAvailable();
            if (adapter == null) {
                return Mono.error(new FeatureDisabledException("catalog.preview"));
            }
            return adapter.preview(tenant, engine, bounded);
        });
    }

    @Override
    public Mono<Map<String, Object>> usage(Tenant tenant, Layer layer, Database database, Table table) {
        return onTable(tenant, layer, database, table, Mono.error(new FeatureDisabledException("catalog.usage")));
    }
}

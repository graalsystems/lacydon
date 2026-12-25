package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.TreeSet;
import java.util.Set;
import java.util.LinkedHashSet;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import graal.systems.system.port.LakeAccessInputPort;
import graal.systems.system.iceberg.LakeFiles;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.EngineTable;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.catalog.TablePreview;
import graal.systems.core.catalog.TableSnapshot;
import graal.systems.core.catalog.TableStatistics;
import graal.systems.meta.adapter.TablePreviewAdapter;
import graal.systems.core.catalog.TableMaintenance;
import graal.systems.meta.adapter.TableMaintenanceAdapter;
import graal.systems.meta.adapter.TechnicalCatalogAdapter;
import graal.systems.system.port.TableMaintenanceInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.DataWarehouse;
import graal.systems.system.DataWarehouseQuery;
import graal.systems.system.TenantSchemas;
import graal.systems.system.adapter.IcebergTableCatalogAdapter;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.domain.PageRequest;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;

/**
 * The bridges from the GOVERNANCE catalog (meta) to the TECHNICAL catalog and the query engine
 * (system), 2026-10-19.
 *
 * <ul>
 *   <li>{@link TechnicalCatalogAdapter} → {@code system.iceberg} ({@link IcebergTableCatalogAdapter}): the
 *       namespace is ALWAYS the tenant's ({@link TenantSchemas}); another requested namespace returns
 *       empty. The first segment of full names is the Trino catalog of the platform warehouse
 *       ({@code graal.datawarehouse.trino.catalog}, that of {@code JdbcDataWarehouseSqlAdapter});</li>
 *   <li>{@link TablePreviewAdapter} → {@code queryDataWarehouse} of {@code system}, UNDER THE CALLER'S
 *       IDENTITY (no {@link InternalCall}): {@code /datawarehouse/read} permission, read-only guard,
 *       plan check, caps. Only the LOOKUP of the tenant's trino warehouse is done under
 *       the platform's identity, to distinguish "no warehouse" (501) from "no permission" (403).
 *       {@link TablePreviewAdapter#allowsPreview} returns this same permission, checked under the caller's
 *       identity, without a query: it decides the min/max bounds of the statistics (security review of
 *       2026-10-20).</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class CatalogBridges {

    private final ObjectProvider<IcebergTableCatalogAdapter> iceberg;
    private final DataWarehouseManagerInputPort warehouses;
    private final InternalCall internalCall;
    private final RbacService rbacService;
    private final String trinoCatalog;

    public CatalogBridges(ObjectProvider<IcebergTableCatalogAdapter> iceberg, DataWarehouseManagerInputPort warehouses, InternalCall internalCall,
                          RbacService rbacService, @Value("${graal.datawarehouse.trino.catalog:iceberg}") String trinoCatalog) {
        this.iceberg = iceberg;
        this.warehouses = warehouses;
        this.internalCall = internalCall;
        this.rbacService = rbacService;
        this.trinoCatalog = trinoCatalog == null || trinoCatalog.isBlank() ? "iceberg" : trinoCatalog;
    }

    /**
     * The {@code hive-metastore} connections published to the catalog (ADR 0106, lot H2b), under the PLATFORM's
     * identity: harvesting is a background round, without a caller. Publication itself required {@code
     * /catalog/create} on the tenant; the secret binding (project, destination, keytab label) is re-checked at each
     * harvest.
     */
    @Bean
    public graal.systems.meta.adapter.ExternalCatalogAdapter metaExternalCatalogBridge(
            ObjectProvider<graal.systems.system.port.DataConnectionManagerInputPort> connections) {
        return new graal.systems.meta.adapter.ExternalCatalogAdapter() {
            @Override
            public reactor.core.publisher.Flux<Source> sources(Tenant tenant) {
                graal.systems.system.port.DataConnectionManagerInputPort port = connections.getIfAvailable();
                return port == null ? reactor.core.publisher.Flux.empty()
                        : CatalogBridges.this.internalCall.as(tenant.getId(), port.internalPublishedConnections(tenant)
                        .map(c -> new Source(c.getId(), c.getProjectId(), c.getName())));
            }

            @Override
            public Mono<java.util.List<graal.systems.core.catalog.EngineTable>> harvest(Tenant tenant, Source source, int max) {
                graal.systems.system.port.DataConnectionManagerInputPort port = connections.getIfAvailable();
                return port == null ? Mono.empty()
                        : CatalogBridges.this.internalCall.as(tenant.getId(), port.internalHarvest(tenant, source.projectId(), source.id(), max));
            }
        };
    }

    @Bean
    public TechnicalCatalogAdapter metaTechnicalCatalogBridge() {
        return new TechnicalCatalogAdapter() {
            private IcebergTableCatalogAdapter source() {
                return CatalogBridges.this.iceberg.getIfAvailable();
            }

            private boolean own(Tenant tenant, String namespace) {
                return namespace != null && namespace.equals(TenantSchemas.of(tenant));
            }

            @Override
            public boolean enabled() {
                IcebergTableCatalogAdapter source = source();
                return source != null && source.enabled();
            }

            @Override
            public String engineCatalog() {
                return CatalogBridges.this.trinoCatalog;
            }

            @Override
            public String namespace(Tenant tenant) {
                return TenantSchemas.of(tenant);
            }

            @Override
            public Flux<EngineTable> listTables(Tenant tenant, int max) {
                return enabled() ? source().listTables(tenant, max) : Flux.empty();
            }

            @Override
            public Mono<EngineTable> loadTable(Tenant tenant, String namespace, String name) {
                return enabled() && own(tenant, namespace) ? source().loadTable(tenant, name) : Mono.empty();
            }

            @Override
            public Flux<TableSnapshot> snapshots(Tenant tenant, String namespace, String name, int limit) {
                return enabled() && own(tenant, namespace) ? source().snapshots(tenant, name, limit) : Flux.empty();
            }

            @Override
            public Mono<TableStatistics> statistics(Tenant tenant, String namespace, String name) {
                return enabled() && own(tenant, namespace) ? source().statistics(tenant, name) : Mono.empty();
            }
        };
    }

    /** ADR 0135: maintenance of lake tables, the system module's queue; 501 without it. */
    @Bean
    public TableMaintenanceAdapter metaTableMaintenanceBridge(ObjectProvider<TableMaintenanceInputPort> maintenance) {
        return new TableMaintenanceAdapter() {
            private TableMaintenanceInputPort port() {
                TableMaintenanceInputPort port = maintenance.getIfAvailable();
                if (port == null) {
                    throw new FeatureDisabledException("iceberg.maintenance");
                }
                return port;
            }

            @Override
            public Mono<TableMaintenance> enqueue(Tenant tenant, String table, TableMaintenance.Request request, String requestedBy) {
                return Mono.defer(() -> port().enqueue(tenant, table, request, requestedBy));
            }

            @Override
            public Flux<TableMaintenance> latest(Tenant tenant, String table, int limit) {
                return Flux.defer(() -> port().latest(tenant, table, limit));
            }

            @Override
            public Mono<TableMaintenance> find(Tenant tenant, String table, String id) {
                return Mono.defer(() -> port().find(tenant, table, id));
            }

            @Override
            public Mono<TableMaintenance> cancel(Tenant tenant, String table, String id) {
                return Mono.defer(() -> port().cancel(tenant, table, id));
            }
        };
    }

    /**
     * The tenant's Trino (ADR 0104, lot 2, D3: the oldest {@code running} dedicated Trino), looked up under the
     * platform's identity; empty if there is none.
     */
    Mono<DataWarehouse> trinoWarehouse(Tenant tenant) {
        return this.internalCall.as(tenant.getId(), this.warehouses.findTenantTrino(tenant));
    }

    @Bean
    public TablePreviewAdapter metaTablePreviewBridge(ObjectProvider<LakeAccessInputPort> lake) {
        return new TablePreviewAdapter() {
            @Override
            public Mono<TableStatistics> visibleTo(Tenant tenant, TableEngine engine, TableStatistics statistics) {
                LakeAccessInputPort access = lake.getIfAvailable();
                if (access == null || !access.isGoverned()) {
                    return Mono.just(statistics);
                }
                // The names of the columns as the table has them now: one added since the last synchronization is asked too.
                Set<String> columns = new LinkedHashSet<>();
                statistics.columns().forEach(c -> columns.add(c.name()));
                return ReactiveSecurityContextHolder.getContext()
                        .flatMap(context -> Mono.justOrEmpty(LakeFiles.sessionOf(context.getAuthentication())))
                        .flatMap(session -> access.readerOf(tenant, session))
                        .flatMap(reader -> access.restrictionsNaming(tenant, reader, engine, columns))
                        .map(rules -> {
                            if (!rules.rowFilters().isEmpty()) {
                                return statistics.withoutBounds();
                            }
                            Set<String> masked = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
                            masked.addAll(rules.columnMasks().keySet());
                            return statistics.withoutBounds(masked::contains);
                        })
                        .defaultIfEmpty(statistics.withoutBounds());
            }

            @Override
            public Mono<TablePreview> preview(Tenant tenant, TableEngine engine, int limit) {
                return trinoWarehouse(tenant)
                        .switchIfEmpty(Mono.error(() -> new FeatureDisabledException("catalog.preview")))
                        .flatMap(warehouse -> {
                            DataWarehouseQuery query = new DataWarehouseQuery();
                            // the name comes from the engine reference (set by synchronization), each part in quotes
                            query.setSql(previewSql(engine, limit));
                            query.setLimit(limit);
                            query.setPage(0);
                            return CatalogBridges.this.warehouses.queryDataWarehouse(tenant, warehouse, query);
                        })
                        .map(result -> {
                            List<TablePreview.Column> columns = new ArrayList<>();
                            result.getColumns().forEach(c -> columns.add(new TablePreview.Column(c.getName(), c.getType())));
                            return new TablePreview(engine.qualifiedName(), limit, columns, result.getRows(), result.isTruncated());
                        });
            }

            @Override
            public Mono<Boolean> allowsPreview(Tenant tenant) {
                // The LOOKUP of the warehouse under the platform's identity (like the preview); the PERMISSION, after the
                // as(...), under the caller's — the same one that queryDataWarehouse checks.
                // The right on the table is the caller's business (TableInsightsManager checks it before asking), and
                // queryDataWarehouse checks it again (ADR 0131): here, only the warehouse.
                return trinoWarehouse(tenant)
                        .flatMap(warehouse -> CatalogBridges.this.rbacService.hasPermission(tenant, CommonActions.DATAWAREHOUSE, warehouse.getId(),
                                CommonActions.DATAWAREHOUSE_READ))
                        .defaultIfEmpty(false);
            }
        };
    }

    /** For tests: the SQL text of a preview. */
    static String previewSql(TableEngine engine, int limit) {
        return "SELECT * FROM " + engine.quotedName() + " LIMIT " + limit;
    }
}

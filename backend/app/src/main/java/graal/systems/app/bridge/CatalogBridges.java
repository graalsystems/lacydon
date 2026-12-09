package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.EngineTable;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.catalog.TablePreview;
import graal.systems.core.catalog.TableSnapshot;
import graal.systems.core.catalog.TableStatistics;
import graal.systems.meta.adapter.TablePreviewAdapter;
import graal.systems.meta.adapter.TechnicalCatalogAdapter;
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
 * Les ponts du catalogue de GOUVERNANCE (meta) vers le catalogue TECHNIQUE et le moteur de requête
 * (system), 2026-10-19.
 *
 * <ul>
 *   <li>{@link TechnicalCatalogAdapter} → {@code system.iceberg} ({@link IcebergTableCatalogAdapter}) : le
 *       namespace est TOUJOURS celui du locataire ({@link TenantSchemas}) ; un autre namespace demandé rend
 *       vide. Le premier segment des noms complets est le catalogue Trino de l'entrepôt de la plateforme
 *       ({@code graal.datawarehouse.trino.catalog}, celui de {@code JdbcDataWarehouseSqlAdapter}) ;</li>
 *   <li>{@link TablePreviewAdapter} → {@code queryDataWarehouse} de {@code system}, SOUS L'IDENTITÉ DE
 *       L'APPELANT (pas d'{@link InternalCall}) : droit {@code /datawarehouse/read}, garde lecture seule,
 *       contrôle du plan, plafonds. Seule la RECHERCHE de l'entrepôt trino du locataire se fait sous
 *       l'identité de la plateforme, pour distinguer « pas d'entrepôt » (501) de « pas le droit » (403).
 *       {@link TablePreviewAdapter#allowsPreview} rend ce même droit, vérifié sous l'identité de l'appelant,
 *       sans requête : il décide des bornes min/max des statistiques (revue de sécurité du 2026-10-20).</li>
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
     * Les connexions {@code hive-metastore} publiées au catalogue (ADR 0106, lot H2b), sous l'identité de la PLATEFORME :
     * la récolte est un tour de fond, sans appelant. La publication elle-même a exigé {@code /catalog/create} sur le
     * locataire ; la liaison du secret (projet, destination, label de keytab) est revérifiée à chaque récolte.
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

    /**
     * Le Trino du locataire (ADR 0104, lot 2, D3 : le plus ancien Trino dédié {@code running}), cherché sous l'identité de
     * la plateforme ; vide s'il n'y en a pas.
     */
    Mono<DataWarehouse> trinoWarehouse(Tenant tenant) {
        return this.internalCall.as(tenant.getId(), this.warehouses.findTenantTrino(tenant));
    }

    @Bean
    public TablePreviewAdapter metaTablePreviewBridge() {
        return new TablePreviewAdapter() {
            @Override
            public Mono<TablePreview> preview(Tenant tenant, TableEngine engine, int limit) {
                return trinoWarehouse(tenant)
                        .switchIfEmpty(Mono.error(() -> new FeatureDisabledException("catalog.preview")))
                        .flatMap(warehouse -> {
                            DataWarehouseQuery query = new DataWarehouseQuery();
                            // le nom vient de la référence moteur (posée par la synchronisation), chaque partie entre guillemets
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
                // La RECHERCHE de l'entrepôt sous l'identité de la plateforme (comme l'aperçu) ; le DROIT, après le
                // as(...), sous celle de l'appelant — le même que queryDataWarehouse vérifie.
                // Un Trino dédié lit le lac sous le compte interne du moteur : l'aperçu exige AUSSI /catalog/read
                // (queryDataWarehouse le vérifie, ADR 0113) ; les bornes min/max suivent le même droit.
                return trinoWarehouse(tenant)
                        .flatMap(warehouse -> CatalogBridges.this.rbacService.hasPermission(tenant, CommonActions.DATAWAREHOUSE, warehouse.getId(),
                                        CommonActions.DATAWAREHOUSE_READ)
                                .flatMap(allowed -> Boolean.TRUE.equals(allowed) && graal.systems.system.DataWarehouseEngines.isDedicatedTrino(warehouse)
                                        ? CatalogBridges.this.rbacService.hasPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.CATALOG_READ)
                                        : Mono.just(allowed)))
                        .defaultIfEmpty(false);
            }
        };
    }

    /** Pour les tests : le texte SQL d'un aperçu. */
    static String previewSql(TableEngine engine, int limit) {
        return "SELECT * FROM " + engine.quotedName() + " LIMIT " + limit;
    }
}

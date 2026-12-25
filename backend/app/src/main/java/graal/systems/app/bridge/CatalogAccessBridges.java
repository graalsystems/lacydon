package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.catalog.EngineTable;
import graal.systems.core.catalog.TableDirectory;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.extension.LakeColumn;
import graal.systems.core.extension.LakeTable;
import graal.systems.meta.port.CatalogSyncInputPort;
import graal.systems.meta.port.TableAccessInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.GrantedResources;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.adapter.LakeCatalogAdapter;
import graal.systems.system.adapter.ReadableTablesAdapter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Who reads which table (ADR 0131): the engine ({@code system}) asks the catalog ({@code meta}), under the caller's
 * identity. Apart from {@link CatalogBridges}, which needs the warehouse manager: that manager needs this bridge.
 */
@Configuration(proxyBeanMethods = false)
public class CatalogAccessBridges {

    /** Without the catalog context: nobody reads a table by its own right. */
    @Bean
    public ReadableTablesAdapter systemReadableTablesBridge(ObjectProvider<TableAccessInputPort> catalog) {
        return tenant -> {
            TableAccessInputPort port = catalog.getIfAvailable();
            return port == null ? Mono.just(Set.of()) : port.readableEngineTables(tenant).collect(Collectors.toSet());
        };
    }

    /**
     * What the decisions at each read need (ADR 0133). The rights say whether a principal reads every table, those the
     * catalog has not seen yet included; otherwise only the catalog can tell which. Without the catalog context, the rights
     * on the whole organization are all that is left.
     */
    @Bean
    public LakeCatalogAdapter systemLakeCatalogBridge(ObjectProvider<TableAccessInputPort> catalog,
                                                      ObjectProvider<CatalogSyncInputPort> synchronization,
                                                      ObjectProvider<RbacService> rights,
                                                      ObjectProvider<InternalCall> internalCall) {
        return new LakeCatalogAdapter() {
            @Override
            public Mono<LakeTable> describe(Tenant tenant, TableEngine table) {
                return Mono.defer(() -> Mono.justOrEmpty(catalog.getIfAvailable()))
                        .flatMap(port -> port.knownTable(tenant, table));
            }

            @Override
            public Mono<LakeTable> refresh(Tenant tenant, TableEngine table) {
                // The question comes from the engine, not from a person: the catalog is written as the platform.
                return Mono.defer(() -> Mono.justOrEmpty(synchronization.getIfAvailable()))
                        .flatMap(sync -> internalCall.getObject()
                                .as(tenant.getId(), sync.onTableChanged(tenant, table.namespace(), table.name())))
                        .map(Optional::of).defaultIfEmpty(Optional.empty())
                        .flatMap(now -> describe(tenant, table)
                                .map(known -> now.map(there -> withColumnsOf(there, known)).orElse(known))
                                // It is there and the catalog does not say so: not a name nobody has ever known.
                                .switchIfEmpty(now.isEmpty() ? Mono.empty() : Mono.error(() -> new IllegalStateException(
                                        "the catalog does not say the table " + table.qualifiedName()))));
            }

            @Override
            public Flux<TableDirectory> sharing(Tenant tenant, TableEngine table, String place) {
                return Mono.defer(() -> Mono.justOrEmpty(catalog.getIfAvailable()))
                        .flatMapMany(port -> port.sharing(tenant, table, place));
            }

            private Mono<Boolean> readsEverything(Tenant tenant, String principalType, String principalId) {
                return rights.getObject()
                        .grantedResources(tenant, CommonActions.CATALOG, CommonActions.CATALOG_READ, principalType, principalId)
                        .map(GrantedResources::all);
            }

            @Override
            public Mono<Boolean> mayRead(Tenant tenant, String principalType, String principalId, TableEngine table) {
                return readsEverything(tenant, principalType, principalId).flatMap(everything -> {
                    TableAccessInputPort port = catalog.getIfAvailable();
                    return everything || port == null ? Mono.just(everything)
                            : port.mayRead(tenant, principalType, principalId, table);
                });
            }

            @Override
            public Flux<TableEngine> readableAmong(Tenant tenant, String principalType, String principalId,
                                                   Set<TableEngine> tables) {
                return readsEverything(tenant, principalType, principalId).flatMapMany(everything -> {
                    if (everything) {
                        return Flux.fromIterable(tables);
                    }
                    TableAccessInputPort port = catalog.getIfAvailable();
                    return port == null ? Flux.empty()
                            : port.readableEngineTables(tenant, principalType, principalId).filter(tables::contains);
                });
            }

            @Override
            public Flux<String> groupsOf(Tenant tenant, String userId) {
                return rights.getObject().groupsOfUser(tenant, userId);
            }
        };
    }

    /**
     * What the catalog says of the table, and the columns it has now that the catalog does not say: another table has just
     * taken this name, or the name of the column is longer than the catalog keeps.
     */
    private static LakeTable withColumnsOf(EngineTable now, LakeTable known) {
        Set<String> said = known.columns().stream().map(LakeColumn::name).collect(Collectors.toSet());
        List<LakeColumn> columns = new ArrayList<>(known.columns());
        Stream.ofNullable(now.columns()).flatMap(List::stream).filter(c -> !said.contains(c.name()))
                .forEach(c -> columns.add(new LakeColumn(c.name(), c.trinoType(), null, false)));
        return new LakeTable(known.tableId(), known.engine(), columns, known.uuid());
    }
}

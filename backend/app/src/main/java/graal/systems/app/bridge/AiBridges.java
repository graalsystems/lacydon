package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AiException;
import graal.systems.ai.adapter.CatalogAdapter;
import graal.systems.ai.adapter.DataQueryAdapter;
import graal.systems.ai.adapter.LowCodeVerifierAdapter;
import graal.systems.code.port.LowCodeManagerInputPort;
import graal.systems.core.Field;
import graal.systems.core.Metadata;
import graal.systems.core.Table;
import graal.systems.meta.port.MetaManagerInputPort;
import tools.jackson.databind.json.JsonMapper;
import graal.systems.core.Tenant;
import graal.systems.system.DataWarehouse;
import graal.systems.system.DataWarehouseQuery;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.domain.PageRequest;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The bridges from the {@code ai} context (ADR 0080) to {@code system}.
 *
 * <h2>Under the CALLER's identity, not that of the internal call</h2>
 * <p>Unlike the other bridges ({@link InternalCall}), these elevate nothing: they call the
 * input port in the security context of the request. The RAG that indexes a table, or the assistant
 * that documents a dataset, therefore reads exactly what the user would read through
 * {@code POST /datawarehouses/{id}/queries} — same permissions ({@code /datawarehouse/read}), same
 * "read-only" guard, same row and cell caps.</p>
 */
@Configuration(proxyBeanMethods = false)
public class AiBridges {

    private final DataWarehouseManagerInputPort warehouses;
    private final MetaManagerInputPort meta;
    private final LowCodeManagerInputPort lowcode;
    private final JsonMapper json;

    public AiBridges(DataWarehouseManagerInputPort warehouses, MetaManagerInputPort meta, LowCodeManagerInputPort lowcode, JsonMapper json) {
        this.warehouses = warehouses;
        this.meta = meta;
        this.lowcode = lowcode;
        this.json = json;
    }

    Mono<DataWarehouse> warehouse(Tenant tenant, String id) {
        if (id != null) {
            return this.warehouses.findDataWarehouseById(tenant, id)
                    .switchIfEmpty(Mono.error(() -> AiException.notFound("DATAWAREHOUSE_NOT_FOUND", "Data warehouse " + id + " does not exist")));
        }
        // ADR 0104, lot 2, D3: without datawarehouse_id, the tenant's Trino (the oldest running dedicated Trino).
        return this.warehouses.findTenantTrino(tenant)
                .switchIfEmpty(Mono.error(() -> AiException.badRequest("DATAWAREHOUSE_TRINO_REQUIRED",
                        "This tenant has no running Trino: create a dedicated Trino (a data warehouse of type trino on a trusted infrastructure) and start it, or name datawarehouse_id")));
    }

    @Bean
    public DataQueryAdapter aiDataQueryBridge() {
        return (tenant, datawarehouseId, sql, limit) -> warehouse(tenant, datawarehouseId).flatMap(warehouse -> {
            DataWarehouseQuery query = new DataWarehouseQuery();
            query.setSql(sql);
            query.setLimit(limit);
            query.setPage(0);
            return this.warehouses.queryDataWarehouse(tenant, warehouse, query);
        }).map(result -> {
            List<String> columns = new ArrayList<>();
            List<String> types = new ArrayList<>();
            result.getColumns().forEach(c -> {
                columns.add(c.getName());
                types.add(c.getType());
            });
            return new DataQueryAdapter.Result(columns, types, result.getRows(), result.isTruncated());
        });
    }

    // --- catalog (meta), under the caller's identity -------------------------------------------

    private Mono<Object[]> locate(Tenant tenant, String layerId, String databaseId, String table) {
        return this.meta.findLayerByIdOrName(tenant, layerId)
                .switchIfEmpty(Mono.error(() -> AiException.notFound("LAYER_NOT_FOUND", "Layer " + layerId + " does not exist")))
                .flatMap(layer -> this.meta.findDatabaseByIdOrName(tenant, layer, databaseId)
                        .switchIfEmpty(Mono.error(() -> AiException.notFound("DATABASE_NOT_FOUND", "Database " + databaseId + " does not exist")))
                        .flatMap(database -> this.meta.findTableByIdOrName(tenant, layer, database, table)
                                .switchIfEmpty(Mono.error(() -> AiException.notFound("TABLE_NOT_FOUND", "Table " + table + " does not exist")))
                                .map(t -> new Object[]{layer, database, t})));
    }

    private Mono<CatalogAdapter.TableInfo> info(Tenant tenant, Object[] located) {
        graal.systems.core.Layer layer = (graal.systems.core.Layer) located[0];
        graal.systems.core.Database database = (graal.systems.core.Database) located[1];
        Table table = (Table) located[2];
        return this.meta.findFields(tenant, layer, database, table).collectList().map(fields -> {
            List<CatalogAdapter.FieldInfo> out = new ArrayList<>();
            for (Field f : fields) {
                out.add(new CatalogAdapter.FieldInfo(f.getName(), f.getType(), f.getDescription()));
            }
            Map<String, Object> metadata = table.getMetadata() == null ? Map.of() : new LinkedHashMap<>(table.getMetadata().any());
            return new CatalogAdapter.TableInfo(layer.getId(), database.getId(),
                    database.getTechnicalName() != null ? database.getTechnicalName() : database.getName(), table.getId(),
                    table.getName(), table.getTechnicalName(), table.getDescription(), out, metadata);
        });
    }

    @Bean
    public CatalogAdapter aiCatalogBridge() {
        return new CatalogAdapter() {
            @Override
            public Mono<TableInfo> table(Tenant tenant, String layerId, String databaseId, String table) {
                return locate(tenant, layerId, databaseId, table).flatMap(located -> info(tenant, located));
            }

            @Override
            public Mono<TableInfo> describe(Tenant tenant, String layerId, String databaseId, String table, String description,
                                            Map<String, Object> metadata) {
                return locate(tenant, layerId, databaseId, table).flatMap(located -> {
                    Table old = (Table) located[2];
                    Table updated = AiBridges.this.json.convertValue(old, Table.class);
                    updated.setDescription(description);
                    Metadata merged = new Metadata();
                    if (old.getMetadata() != null) {
                        old.getMetadata().any().forEach(merged::set);
                    }
                    metadata.forEach(merged::set);
                    updated.setMetadata(merged);
                    return AiBridges.this.meta.updateTable(tenant, (graal.systems.core.Layer) located[0], (graal.systems.core.Database) located[1], old, updated)
                            .then(locate(tenant, layerId, databaseId, table)).flatMap(again -> info(tenant, again));
                });
            }
        };
    }

    // --- low-code engine (code), under the caller's identity ------------------------------------

    @Bean
    public LowCodeVerifierAdapter aiLowCodeVerifierBridge() {
        return (tenant, language, dag) -> {
            Map<String, Object> action = new LinkedHashMap<>();
            action.put("type", "verify");
            action.put("language", language);
            action.put("dag", dag);
            // The engine returns [schemas per task, compatible languages] for a valid DAG, and 4xx for a refused
            // DAG (INVALID_DEFINITION, with its message): both become a {valid, …} report.
            // Any other error (engine unreachable, permission) propagates as is.
            return this.lowcode.applyTask(tenant, this.json.valueToTree(action))
                    .flatMap(blob -> blob.toBytes())
                    .map(bytes -> {
                        Object parsed = this.json.readValue(new String(bytes, StandardCharsets.UTF_8), Object.class);
                        Map<String, Object> report = new LinkedHashMap<>();
                        report.put("valid", true);
                        if (parsed instanceof List<?> list && list.size() == 2) {
                            report.put("schemas", list.get(0));
                            report.put("compatible_frameworks", list.get(1));
                        } else {
                            report.put("engine", parsed);
                        }
                        return report;
                    })
                    .onErrorResume(graal.systems.core.InternalException.class, e -> {
                        if (e.getError() == null || !"INVALID_DEFINITION".equals(e.getError().getCode())) {
                            return Mono.error(e);
                        }
                        Map<String, Object> report = new LinkedHashMap<>();
                        report.put("valid", false);
                        report.put("errors", List.of(String.valueOf(e.getError().getMessage())));
                        return Mono.just(report);
                    });
        };
    }
}

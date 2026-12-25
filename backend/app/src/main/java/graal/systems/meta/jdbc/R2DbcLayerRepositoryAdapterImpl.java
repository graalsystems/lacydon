package graal.systems.meta.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.stream.Stream;
import java.util.Set;
import java.util.Objects;
import java.util.List;
import graal.systems.core.NothingWrittenException;
import graal.systems.meta.StandardErrorCodes;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import graal.systems.core.Tenant;
import graal.systems.core.json.JsonUtils;
import graal.systems.core.Layer;
import graal.systems.meta.adapter.LayerRepositoryAdapter;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcLayerRepositoryAdapterImpl implements LayerRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, Layer> layerMapper = (row, meta) -> {
        Layer layer = new Layer();
        layer.setId(row.get("id", String.class));
        layer.setCreated(row.get("created", Instant.class));
        layer.setUpdated(row.get("updated", Instant.class));
        layer.setName(row.get("name", String.class));
        layer.setDescription(row.get("description", String.class));
        layer.setTechnicalName(row.get("technical_name", String.class));
        layer.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        return layer;
    };

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    @Override
    public Mono<Layer> createLayer(Tenant tenant, Layer layer) {
        return this.databaseClient
                .sql("""
                        insert into s_meta.layer (
                            id, 
                            tenant_id,
                            name,
                            technical_name,
                            description, 
                            created, 
                            updated,
                            metadata
                        ) values (
                            :id, 
                            :tenant_id, 
                            :name,
                            :technical_name,
                            :description, 
                            :created, 
                            :updated,
                            :metadata
                        )
                        """)
                .bind("id", layer.getId())
                .bind("tenant_id", tenant.getId())
                .bind("name", layer.getName())
                .bind("technical_name", layer.getTechnicalName())
                .bind("description", fromOrEmpty(layer.getDescription(), String.class))
                .bind("created", layer.getCreated())
                .bind("updated", layer.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, layer.getMetadata(), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(layer);
    }

    @Override
    public Mono<Void> deleteLayerByIdOrName(Tenant tenant, String idOrName) {
        return this.databaseClient
                .sql("delete from s_meta.layer where tenant_id = :tenant_id and (technical_name = :name OR id = :id)")
                .bind("tenant_id", tenant.getId())
                .bind("name", idOrName)
                .bind("id", idOrName)
                .fetch().rowsUpdated()
                // Debt 29: zero rows deleted = nothing happened → 404, not 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.LAYER_NOT_FOUND.getError(idOrName)));
    }

    @Override
    public Mono<Layer> updateLayer(Tenant tenant, Layer layer) {
        return this.databaseClient
                .sql("""
                        update s_meta.layer set 
                        name = :name,
                        description = :description, 
                        metadata = :metadata,
                        updated = :updated
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("name", fromOrEmpty(layer.getName(), String.class))
                .bind("description", fromOrEmpty(layer.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, layer.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("updated", layer.getUpdated())
                .bind("tenant_id", tenant.getId())
                .bind("id", layer.getId())
                .fetch().rowsUpdated()
                // Debt 29: zero rows written = the resource is no longer there (or out of scope) → 404, not 200.
                .flatMap(NothingWrittenException.atLeastOne(layer, () -> StandardErrorCodes.LAYER_NOT_FOUND.getError(layer.getId())))
                ;
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Layer> findLayers(Tenant tenant) {
        String sql = "select * from s_meta.layer where tenant_id = :tenant_id";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .map(this.layerMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Layer> findVisibleLayers(Tenant tenant, Set<String> resourceIds) {
        if (resourceIds.isEmpty()) {
            return Flux.empty();
        }
        return this.databaseClient
                .sql("""
                        select l.* from s_meta.layer l
                        where l.tenant_id = :tenant_id and (l.id = any(:ids) or exists (
                            select 1 from s_meta.database d
                            where d.tenant_id = l.tenant_id and d.layer_id = l.id and (d.id = any(:ids) or exists (
                                select 1 from s_meta."table" t
                                where t.tenant_id = d.tenant_id and t.database_id = d.id and t.id = any(:ids)))))
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("ids", resourceIds.toArray(new String[0]))
                .map(this.layerMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<List<String>> findCatalogAncestors(Tenant tenant, String resourceId) {
        return this.databaseClient
                .sql("""
                        select null as database_id, null as layer_id from s_meta.layer
                        where tenant_id = :tenant_id and id = :id
                        union all
                        select null, layer_id from s_meta.database
                        where tenant_id = :tenant_id and id = :id
                        union all
                        select d.id, d.layer_id from s_meta."table" t
                        join s_meta.database d on d.tenant_id = t.tenant_id and d.id = t.database_id
                        where t.tenant_id = :tenant_id and t.id = :id
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("id", resourceId)
                .map((row, meta) -> Stream.of(row.get("database_id", String.class), row.get("layer_id", String.class))
                        .filter(Objects::nonNull)
                        .toList())
                .all()
                .next();
    }

    @Override
    public Mono<Layer> findLayerByIdOrName(Tenant tenant, String idOrName) {
        return this.databaseClient
                .sql("select * from s_meta.layer where tenant_id = :tenant_id and (technical_name = :name OR id = :id)")
                .bind("tenant_id", tenant.getId())
                .bind("name", idOrName)
                .bind("id", idOrName)
                .map(this.layerMapper)
                .one();
    }
}

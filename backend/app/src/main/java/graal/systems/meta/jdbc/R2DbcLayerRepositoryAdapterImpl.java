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
                // Dette 29 : zéro ligne supprimée = rien n'a eu lieu → 404, pas 202.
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
                // Dette 29 : zéro ligne écrite = la ressource n'est plus là (ou hors périmètre) → 404, pas 200.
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

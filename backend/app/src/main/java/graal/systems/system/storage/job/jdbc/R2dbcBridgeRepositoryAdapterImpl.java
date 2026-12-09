package graal.systems.system.storage.job.jdbc;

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
import graal.systems.system.StandardErrorCodes;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import graal.systems.system.Bridge;
import graal.systems.system.adapter.BridgeRepositoryAdapter;
import graal.systems.core.Tenant;
import graal.systems.core.json.JsonUtils;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.UUID;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcBridgeRepositoryAdapterImpl implements BridgeRepositoryAdapter {

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    public BiFunction<Row, RowMetadata, Bridge> bridgeMapper = (row, meta) -> {
        Bridge bridge = new Bridge();
        bridge.setId(row.get("id", String.class));
        bridge.setType(row.get("type", String.class));
        bridge.setUpdated(row.get("updated", Instant.class));
        bridge.setCreated(row.get("created", Instant.class));
        bridge.setDescription(row.get("description", String.class));
        bridge.setConfiguration(JsonUtils.parseJson(getObjectMapper(), row.get("configuration", String.class), new TypeReference<>() {
        }));
        bridge.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        bridge.setLocked(row.get("locked", Boolean.class));
        bridge.setOwner(row.get("owner", String.class));
        return bridge;
    };

    @Override
    public Mono<Bridge> updateBridge(Tenant tenant, Bridge bridge) {
        return this.databaseClient
                .sql("""
                        update s_system.bridge set 
                        configuration = :configuration,
                        description = :description, 
                        metadata = :metadata,
                        updated = :updated,
                        locked = :locked
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("configuration", fromOrEmpty(JsonUtils.toJson(this.objectMapper, bridge.getConfiguration(), new TypeReference<>() {
                }), String.class))
                .bind("description", fromOrEmpty(bridge.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, bridge.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("updated", bridge.getUpdated())
                .bind("locked", bridge.isLocked())
                .bind("tenant_id", tenant.getId())
                .bind("id", bridge.getId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne écrite = la ressource n'est plus là (ou hors périmètre) → 404, pas 200.
                .flatMap(NothingWrittenException.atLeastOne(bridge, () -> StandardErrorCodes.BRIDGE_NOT_FOUND.getError(bridge.getId())))
                ;
    }

    @Override
    public Mono<Bridge> createBridge(Tenant tenant, Bridge bridge) {
        bridge.setId(UUID.randomUUID().toString());
        return this.databaseClient
                .sql("""
                        insert into s_system.bridge (
                            id, 
                            tenant_id, 
                            type,
                            created, 
                            description, 
                            updated,
                            configuration,
                            metadata,
                            owner,
                            locked
                        ) values (
                            :id, 
                            :tenant_id, 
                            :type,
                            :created, 
                            :description, 
                            :updated,
                            :configuration,
                            :metadata,
                            :owner,
                            :locked
                        )
                        """)
                .bind("id", bridge.getId())
                .bind("tenant_id", tenant.getId())
                .bind("type", bridge.getType())
                .bind("created", bridge.getCreated())
                .bind("description", fromOrEmpty(bridge.getDescription(), String.class))
                .bind("updated", bridge.getUpdated())
                .bind("configuration", fromOrEmpty(JsonUtils.toJson(this.objectMapper, bridge.getConfiguration(), new TypeReference<>() {
                }), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, bridge.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("locked", bridge.isLocked())
                .bind("owner", fromOrEmpty(bridge.getOwner(), String.class))
                .then()
                .thenReturn(bridge);
    }

    @Override
    public Mono<Void> deleteBridge(Tenant tenant, Bridge bridge) {
        return this.databaseClient
                .sql("delete from s_system.bridge where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", bridge.getId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne supprimée = rien n'a eu lieu → 404, pas 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.BRIDGE_NOT_FOUND.getError(bridge.getId())));
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Bridge> findAllBridges(Tenant tenant) {
        String sql = "select * from s_system.bridge where tenant_id = :tenant_id";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .map(this.bridgeMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Page<Bridge>> findAllBridges(Tenant tenant, Pageable pageable) {
        String sql = "select * from s_system.bridge where tenant_id = :tenant_id limit :limit offset :offset";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .bind("limit", pageable.getPageSize())
                .bind("offset", pageable.getOffset())
                .map(this.bridgeMapper)
                .all()
                .collectList()
                .map(r -> new PageImpl<>(r, pageable, 0)); // TODO
    }

    @Transactional(readOnly = true)
    public Mono<Bridge> findBridgeById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_system.bridge where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.bridgeMapper)
                .one();
    }
}

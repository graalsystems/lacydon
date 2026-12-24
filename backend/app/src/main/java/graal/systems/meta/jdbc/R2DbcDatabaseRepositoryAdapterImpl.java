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
import graal.systems.core.Database;
import graal.systems.core.Layer;
import graal.systems.meta.adapter.DatabaseRepositoryAdapter;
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
public class R2DbcDatabaseRepositoryAdapterImpl implements DatabaseRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, Database> databaseMapper = (row, meta) -> {
        Database database = new Database();
        database.setId(row.get("id", String.class));
        database.setCreated(row.get("created", Instant.class));
        database.setUpdated(row.get("updated", Instant.class));
        database.setName(row.get("name", String.class));
        database.setDescription(row.get("description", String.class));
        database.setTechnicalName(row.get("technical_name", String.class));
        return database;
    };

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    @Override
    public Mono<Database> createDatabase(Tenant tenant, Layer layer, Database database) {
        return this.databaseClient
                .sql("""
                        insert into s_meta.database (
                            id, 
                            tenant_id,
                            layer_id,
                            name,
                            technical_name,
                            description, 
                            created, 
                            updated,
                            metadata
                        ) values (
                            :id, 
                            :tenant_id, 
                            :layer_id,
                            :name,
                            :technical_name,
                            :description, 
                            :created, 
                            :updated,
                            :metadata
                        )
                        """)
                .bind("id", database.getId())
                .bind("tenant_id", tenant.getId())
                .bind("layer_id", layer.getId())
                .bind("name", database.getName())
                .bind("technical_name", database.getTechnicalName())
                .bind("description", fromOrEmpty(database.getDescription(), String.class))
                .bind("created", database.getCreated())
                .bind("updated", database.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, database.getMetadata(), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(database);
    }

    @Override
    public Mono<Void> deleteDatabaseById(Tenant tenant, Layer layer, String id) {
        // Before (debt 29, 2026-10-02): "technical_name = :name" received the database's ID — no
        // row deleted, 202 returned; and without layer_id, a real name would have targeted all layers.
        return this.databaseClient
                .sql("delete from s_meta.database where tenant_id = :tenant_id and layer_id = :layer_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("layer_id", layer.getId())
                .bind("id", id)
                .fetch().rowsUpdated()
                // Debt 29: zero rows deleted = nothing happened → 404, not 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.DATABASE_NOT_FOUND.getError(id)));
    }

    @Override
    public Mono<Database> updateDatabase(Tenant tenant, Layer layer, Database database) {
        return this.databaseClient
                .sql("""
                        update s_meta.database set 
                        name = :name,
                        description = :description, 
                        metadata = :metadata,
                        updated = :updated
                        where tenant_id = :tenant_id and layer_id = :layer_id and id = :id
                        """)
                .bind("name", database.getName())
                .bind("description", fromOrEmpty(database.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, database.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("updated", database.getUpdated())
                .bind("tenant_id", tenant.getId())
                .bind("layer_id", layer.getId())
                .bind("id", database.getId())
                .fetch().rowsUpdated()
                // Debt 29: zero rows written = the resource is no longer there (or out of scope) → 404, not 200.
                .flatMap(NothingWrittenException.atLeastOne(database, () -> StandardErrorCodes.DATABASE_NOT_FOUND.getError(database.getId())))
                ;
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Database> findDatabases(Tenant tenant, Layer layer) {
        String sql = "select * from s_meta.database where tenant_id = :tenant_id and layer_id = :layer_id";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .bind("layer_id", layer.getId())
                .map(this.databaseMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Database> findVisibleDatabases(Tenant tenant, Layer layer, java.util.Set<String> resourceIds) {
        if (resourceIds.isEmpty()) {
            return Flux.empty();
        }
        return this.databaseClient
                .sql("""
                        select d.* from s_meta.database d
                        where d.tenant_id = :tenant_id and d.layer_id = :layer_id and (d.id = any(:ids) or exists (
                            select 1 from s_meta."table" t
                            where t.tenant_id = d.tenant_id and t.database_id = d.id and t.id = any(:ids)))
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("layer_id", layer.getId())
                .bind("ids", resourceIds.toArray(new String[0]))
                .map(this.databaseMapper)
                .all();
    }

    @Override
    public Mono<Database> findDatabaseByIdOrName(Tenant tenant, Layer layer, String idOrName) {
        return this.databaseClient
                .sql("select * from s_meta.database where tenant_id = :tenant_id and layer_id = :layer_id and (technical_name = :name OR id = :id)")
                .bind("tenant_id", tenant.getId())
                .bind("layer_id", layer.getId())
                .bind("name", idOrName)
                .bind("id", idOrName)
                .map(this.databaseMapper)
                .one();
    }
}

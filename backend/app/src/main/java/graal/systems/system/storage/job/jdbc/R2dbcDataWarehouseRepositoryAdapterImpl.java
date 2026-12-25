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
import graal.systems.system.DataWarehouse;
import graal.systems.system.adapter.DataWarehouseRepositoryAdapter;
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
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcDataWarehouseRepositoryAdapterImpl implements DataWarehouseRepositoryAdapter {

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    public BiFunction<Row, RowMetadata, DataWarehouse> dataWarehouseMapper = (row, meta) -> {
        DataWarehouse dataWarehouse = new DataWarehouse();
        dataWarehouse.setId(row.get("id", String.class));
        dataWarehouse.setUpdated(row.get("updated", Instant.class));
        dataWarehouse.setCreated(row.get("created", Instant.class));
        dataWarehouse.setName(row.get("name", String.class));
        dataWarehouse.setDescription(row.get("description", String.class));
        dataWarehouse.setInfrastructureId(row.get("infrastructure_id", String.class));
        dataWarehouse.setIdentityId(row.get("identity_id", String.class));
        dataWarehouse.setEngineDecisions(Boolean.TRUE.equals(row.get("engine_decisions", Boolean.class)));
//        dataWarehouse.setInstanceType(row.get("instance_type", String.class));
        dataWarehouse.setOwner(row.get("owner", String.class));
        dataWarehouse.setType(row.get("type", String.class));
        dataWarehouse.setPassword(row.get("password", String.class));
        dataWarehouse.setUsername(row.get("username", String.class));

        dataWarehouse.setVersion(row.get("version", String.class));
//        dataWarehouse.setType(row.get("type", String.class));
        dataWarehouse.setOptions(JsonUtils.parseJson(getObjectMapper(), row.get("options", String.class), new TypeReference<>() {
        }));
        dataWarehouse.setLabels(JsonUtils.parseJson(getObjectMapper(), row.get("labels", String.class), new TypeReference<>() {
        }));
        dataWarehouse.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        return dataWarehouse;
    };

    public BiFunction<Row, RowMetadata, Long> totalMapper = (row, meta) -> row.get("total", Long.class);

    @Override
    public Mono<DataWarehouse> updateDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse) {
        return this.databaseClient
                .sql("""
                        update s_system.datawarehouse set 
                        name = :name,
                        description = :description, 
                        username = :username, 
                        metadata = :metadata,
                        labels = :labels,
                        options = :options,
                        version = coalesce(:version, version),
                        updated = :updated
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("name", dataWarehouse.getName())
                .bind("username", fromOrEmpty(dataWarehouse.getUsername(), String.class))
                .bind("description", fromOrEmpty(dataWarehouse.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, dataWarehouse.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("options", JsonUtils.toJson(this.objectMapper, dataWarehouse.getOptions(), new TypeReference<>() {
                }))
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, dataWarehouse.getLabels(), new TypeReference<>() {
                }), String.class))
                // The major version changes at the switchover of an upgrade (ADR 0100, addendum): without it, the row stayed on
                // the old one.
                // Absent from the object (partial update) = kept as is.
                .bind("version", fromOrEmpty(dataWarehouse.getVersion(), String.class))
                .bind("updated", dataWarehouse.getUpdated())
                .bind("tenant_id", tenant.getId())
                .bind("id", dataWarehouse.getId())
                .fetch().rowsUpdated()
                // Debt 29: zero rows written = the resource is no longer there (or out of scope) → 404, not 200.
                .flatMap(NothingWrittenException.atLeastOne(dataWarehouse, () -> StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.getError(dataWarehouse.getId())))
                ;
    }

    @Override
    public Mono<DataWarehouse> createDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse) {
        return this.databaseClient
                .sql("""
                        insert into s_system.datawarehouse (
                            id, 
                            tenant_id, 
                            created, 
                            name, 
                            description, 
                            owner, 
                            type, 
                            username, 
                            password, 
                            options, 
                            version, 
                            updated,
                            infrastructure_id,
                            identity_id,
                            labels,
                            metadata,
                            engine_decisions
                        ) values (
                            :id, 
                            :tenant_id, 
                            :created, 
                            :name, 
                            :description, 
                            :owner, 
                            :type, 
                            :username, 
                            :password, 
                            :options, 
                            :version, 
                            :updated,
                            :infrastructure_id,
                            :identity_id,
                            :labels,
                            :metadata,
                            :engine_decisions
                        )
                        """)
                .bind("id", dataWarehouse.getId())
                .bind("tenant_id", tenant.getId())
                .bind("created", dataWarehouse.getCreated())
                .bind("name", dataWarehouse.getName())
                .bind("description", fromOrEmpty(dataWarehouse.getDescription(), String.class))
                .bind("owner", dataWarehouse.getOwner())
                .bind("type", dataWarehouse.getType())
                .bind("version", dataWarehouse.getVersion())
//                .bind("type", dataWarehouse.getType())
                .bind("infrastructure_id", fromOrEmpty(dataWarehouse.getInfrastructureId(), String.class))
                .bind("username", fromOrEmpty(dataWarehouse.getUsername(), String.class))
                .bind("password", fromOrEmpty(dataWarehouse.getPassword(), String.class))
                .bind("options", JsonUtils.toJson(this.objectMapper, dataWarehouse.getOptions(), new TypeReference<>() {
                }))
                .bind("identity_id", fromOrEmpty(dataWarehouse.getIdentityId(), String.class))
                .bind("updated", dataWarehouse.getUpdated())
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, dataWarehouse.getLabels(), new TypeReference<>() {
                }), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, dataWarehouse.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("engine_decisions", dataWarehouse.isEngineDecisions())
                .then()
                .thenReturn(dataWarehouse);
    }

    @Override
    public Mono<Void> deleteDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse) {
        return this.databaseClient
                .sql("delete from s_system.datawarehouse where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", dataWarehouse.getId())
                .fetch().rowsUpdated()
                // Debt 29: zero rows deleted = nothing happened → 404, not 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.getError(dataWarehouse.getId())));
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Page<DataWarehouse>> findDataWarehouses(Tenant tenant, Pageable pageable) {
        String resultsSql = "select * from s_system.datawarehouse where tenant_id = :tenant_id limit :limit offset :offset";
        String countSql = "select count(*) as total from s_system.datawarehouse where tenant_id = :tenant_id";
        return Mono.zip(
                        this.databaseClient
                                .sql(resultsSql)
                                .bind("tenant_id", tenant.getId())
                                .bind("limit", pageable.getPageSize())
                                .bind("offset", pageable.getOffset())
                                .map(this.dataWarehouseMapper)
                                .all()
                                .collectList(),
                        this.databaseClient
                                .sql(countSql)
                                .bind("tenant_id", tenant.getId())
                                .map(this.totalMapper)
                                .one()
                )
                .map(r -> new PageImpl<>(r.getT1(), pageable, r.getT2())); // TODO
    }

    @Override
    public Flux<DataWarehouse> findAllDataWarehouses(Tenant tenant) {
        String resultsSql = "select * from s_system.datawarehouse where tenant_id = :tenant_id";
        return this.databaseClient
                .sql(resultsSql)
                .bind("tenant_id", tenant.getId())
                .map(this.dataWarehouseMapper)
                .all();
    }

    /** ADR 0100 §4: the usage of running managed warehouses (the engine is filtered by the caller). */
    @Override
    public Flux<DataWarehouse> findRunningManagedDataWarehouses(Tenant tenant) {
        return this.databaseClient
                .sql("select * from s_system.datawarehouse where tenant_id = :tenant_id and type = 'managed'"
                        + " and infrastructure_id is not null and stopped = false")
                .bind("tenant_id", tenant.getId())
                .map(this.dataWarehouseMapper)
                .all();
    }

    @Override
    public Mono<Boolean> isDataWarehouseStopped(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select stopped from s_system.datawarehouse where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map((row, meta) -> Boolean.TRUE.equals(row.get("stopped", Boolean.class)))
                .one();
    }

    @Override
    public Mono<Void> markDataWarehouseStopped(Tenant tenant, String id, boolean stopped) {
        return this.databaseClient
                .sql("update s_system.datawarehouse set stopped = :stopped where tenant_id = :tenant_id and id = :id")
                .bind("stopped", stopped)
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .fetch().rowsUpdated()
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.getError(id)));
    }

    @Override
    public Mono<String> findMigrationSecretId(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select migration_secret_id from s_system.datawarehouse where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map((row, meta) -> java.util.Optional.ofNullable(row.get("migration_secret_id", String.class)))
                .one()
                .flatMap(Mono::justOrEmpty);
    }

    @Override
    public Mono<Boolean> setMigrationSecretIdIfAbsent(Tenant tenant, String id, String secretId) {
        return this.databaseClient
                .sql("update s_system.datawarehouse set migration_secret_id = :secret_id"
                        + " where tenant_id = :tenant_id and id = :id and migration_secret_id is null")
                .bind("secret_id", secretId)
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .fetch().rowsUpdated()
                .map(n -> n > 0);
    }

    @Override
    public Mono<Boolean> clearMigrationSecretId(Tenant tenant, String id, String expected) {
        return this.databaseClient
                .sql("update s_system.datawarehouse set migration_secret_id = null"
                        + " where tenant_id = :tenant_id and id = :id and migration_secret_id = :expected")
                .bind("expected", expected)
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .fetch().rowsUpdated()
                .map(n -> n > 0);
    }

    @Override
    public Mono<Void> setEngineDecisions(Tenant tenant, String id, boolean decisions) {
        return this.databaseClient
                .sql("update s_system.datawarehouse set engine_decisions = :decisions where tenant_id = :tenant_id and id = :id")
                .bind("decisions", decisions)
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .fetch().rowsUpdated()
                .then();
    }

    @Override
    public Mono<Integer> engineSecretGeneration(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select engine_secret_generation from s_system.datawarehouse where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map((row, meta) -> row.get("engine_secret_generation", Integer.class))
                .one();
    }

    @Override
    public Mono<Integer> rotateEngineSecretGeneration(Tenant tenant, String id) {
        return this.databaseClient
                .sql("update s_system.datawarehouse set engine_secret_generation = engine_secret_generation + 1"
                        + " where tenant_id = :tenant_id and id = :id returning engine_secret_generation")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map((row, meta) -> row.get("engine_secret_generation", Integer.class))
                .one();
    }

    @Override
    public Mono<Integer> rotateEngineSecretGenerationFrom(Tenant tenant, String id, int expected) {
        return this.databaseClient
                .sql("update s_system.datawarehouse set engine_secret_generation = engine_secret_generation + 1"
                        + " where tenant_id = :tenant_id and id = :id and engine_secret_generation = :expected"
                        + " returning engine_secret_generation")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .bind("expected", expected)
                .map((row, meta) -> row.get("engine_secret_generation", Integer.class))
                .one();
    }

    @Override
    public Mono<Void> restoreEngineSecretGeneration(Tenant tenant, String id, int from, int to) {
        return this.databaseClient
                .sql("update s_system.datawarehouse set engine_secret_generation = :to"
                        + " where tenant_id = :tenant_id and id = :id and engine_secret_generation = :from")
                .bind("to", to)
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .bind("from", from)
                .fetch().rowsUpdated()
                .then();
    }

    @Transactional(readOnly = true)
    public Mono<DataWarehouse> findDataWarehouseById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_system.datawarehouse where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.dataWarehouseMapper)
                .one();
    }
}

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

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import graal.systems.system.Model;
import graal.systems.system.ModelVersion;
import graal.systems.system.adapter.ModelMetadataRepositoryAdapter;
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
import java.util.Optional;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcModelMetadataRepositoryAdapterImpl implements ModelMetadataRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, Model> modelMapper = (row, meta) -> {
        Model model = new Model();
        model.setId(row.get("id", String.class));
        model.setName(row.get("name", String.class));
        model.setDescription(row.get("description", String.class));
        model.setUpdated(row.get("updated", Instant.class));
        model.setCreated(row.get("created", Instant.class));
        model.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        model.setLabels(JsonUtils.parseJson(getObjectMapper(), row.get("labels", String.class), new TypeReference<>() {
        }));
        return model;
    };

    public final BiFunction<Row, RowMetadata, ModelVersion> modelVersionMapper = (row, meta) -> {
        ModelVersion version = new ModelVersion();
        version.setId(row.get("id", String.class));
        version.setName(row.get("name", String.class));
        version.setDescription(row.get("description", String.class));
        version.setUpdated(row.get("updated", Instant.class));
        version.setCreated(row.get("created", Instant.class));
        version.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        return version;
    };

    public BiFunction<Row, RowMetadata, Long> totalMapper = (row, meta) -> {
        return row.get("total", Long.class);
    };

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    @Override
    public Mono<Model> createModel(Tenant tenant, Model model) {
        return this.databaseClient
                .sql("""
                        insert into model (
                            id,
                            tenant_id,
                            name,
                            created,
                            description,
                            metadata,
                            updated,
                            labels
                        ) values (
                            :id,
                            :tenant_id,
                            :name,
                            :created,
                            :description,
                            :metadata,
                            :updated,
                            :labels
                        )
                        """)
                .bind("id", model.getId())
                .bind("tenant_id", tenant.getId())
                .bind("name", model.getName())
                .bind("created", model.getCreated())
                .bind("description", fromOrEmpty(model.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, model.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("updated", model.getUpdated())
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, model.getLabels(), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(model);
    }

    @Override
    public Mono<Void> deleteModelById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("delete from s_system.model where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .then();
    }

    @Override
    public Mono<Page<ModelVersion>> findVersionsByModelId(Tenant tenant, String modelId, Pageable pageable, Optional<String> name) {
        // BOUND filters, never concatenated into the SQL (SQL injection found on 2026-10-06).
        java.util.Map<String, Object> filters = new java.util.HashMap<>();
        String resultsSql = "select * from s_system.model_version where tenant_id = :tenant_id and model_id = :model_id";
        String countSql = "select count(*) as total from s_system.model_version where tenant_id = :tenant_id and model_id = :model_id";
        if (name.isPresent()) {
            resultsSql += " and name = :f_name";
            filters.put("f_name", name.get());
            countSql += " and name = :f_name";
        }
        resultsSql += " limit :limit offset :offset";
        return Mono.zip(
                        this.databaseClient
                                .sql(resultsSql)
                                .bindValues(filters)
                                .bind("tenant_id", tenant.getId())
                                .bind("model_id", modelId)
                                .bind("limit", pageable.getPageSize())
                                .bind("offset", pageable.getOffset())
                                .map(this.modelVersionMapper)
                                .all()
                                .collectList(),
                        this.databaseClient
                                .sql(countSql)
                                .bindValues(filters)
                                .bind("tenant_id", tenant.getId())
                                .bind("model_id", modelId)
                                .map(this.totalMapper)
                                .one()
                )
                .map(r -> new PageImpl<>(r.getT1(), pageable, r.getT2()));
    }

    @Override
    public Mono<Void> deleteVersionByModelId(Tenant tenant, Model model, String versionId) {
        return this.databaseClient
                // Before: "from s_system.model", a table without a model_id column — 500, AFTER the blob was erased.
                .sql("delete from s_system.model_version where tenant_id = :tenant_id and id = :id and model_id = :model_id")
                .bind("tenant_id", tenant.getId())
                .bind("id", versionId)
                .bind("model_id", model.getId())
                .then();
    }

    @Override
    public Mono<ModelVersion> findVersionByModelIdAndModelVersionId(Tenant tenant, String modelId, String modelVersionId) {
        String sql = "select * from s_system.model_version where tenant_id = :tenant_id and id = :id and model_id = :model_id";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .bind("id", modelVersionId)
                .bind("model_id", modelId)
                .map(this.modelVersionMapper)
                .one();
    }

    @Override
    public Flux<Model> findAllModels(Tenant tenant) {
        String resultsSql = "select * from s_system.model where tenant_id = :tenant_id";
        return this.databaseClient
                .sql(resultsSql)
                .bind("tenant_id", tenant.getId())
                .map(this.modelMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Page<Model>> findModels(Tenant tenant, Pageable pageable, Optional<String> name) {
        // BOUND filters, never concatenated into the SQL (SQL injection found on 2026-10-06).
        java.util.Map<String, Object> filters = new java.util.HashMap<>();
        String resultsSql = "select * from s_system.model where tenant_id = :tenant_id";
        String countSql = "select count(*) as total from s_system.model where tenant_id = :tenant_id";
        if (name.isPresent()) {
            resultsSql += " and name = :f_name";
            filters.put("f_name", name.get());
            countSql += " and name = :f_name";
        }
        resultsSql += " limit :limit offset :offset";
        return Mono.zip(
                        this.databaseClient
                                .sql(resultsSql)
                                .bindValues(filters)
                                .bind("tenant_id", tenant.getId())
                                .bind("limit", pageable.getPageSize())
                                .bind("offset", pageable.getOffset())
                                .map(this.modelMapper)
                                .all()
                                .collectList(),
                        this.databaseClient
                                .sql(countSql)
                                .bindValues(filters)
                                .bind("tenant_id", tenant.getId())
                                .map(this.totalMapper)
                                .one()
                )
                .map(r -> new PageImpl<>(r.getT1(), pageable, r.getT2()));
    }

    @Transactional(readOnly = true)
    public Mono<Model> findModelById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_system.model where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.modelMapper)
                .one();
    }
}

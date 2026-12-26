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
import graal.systems.system.Endpoint;
import graal.systems.system.Project;
import graal.systems.system.adapter.EndpointRepositoryAdapter;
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
public class R2dbcEndpointRepositoryAdapterImpl implements EndpointRepositoryAdapter {

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    public BiFunction<Row, RowMetadata, Endpoint> endpointMapper = (row, meta) -> {
        Endpoint endpoint = new Endpoint();
        endpoint.setId(row.get("id", String.class));
        endpoint.setUpdated(row.get("updated", Instant.class));
        endpoint.setCreated(row.get("created", Instant.class));
        endpoint.setName(row.get("name", String.class));
        endpoint.setDescription(row.get("description", String.class));
        endpoint.setInfrastructureId(row.get("infrastructure_id", String.class));
        endpoint.setDeviceId(row.get("device_id", String.class));
        endpoint.setInstanceType(row.get("instance_type", String.class));
        endpoint.setOwner(row.get("owner", String.class));

        endpoint.setVersion(row.get("version", String.class));
        endpoint.setType(row.get("type", String.class));
        endpoint.setModelId(row.get("model_id", String.class));
        endpoint.setModelVersion(row.get("model_version", String.class));
        endpoint.setReplicas(row.get("replicas", Integer.class));
        endpoint.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        endpoint.setLabels(JsonUtils.parseJson(getObjectMapper(), row.get("labels", String.class), new TypeReference<>() {
        }));
        endpoint.setUri(JsonUtils.parseJson(getObjectMapper(), row.get("uri", String.class), new TypeReference<>() {
        }));
        return endpoint;
    };

    public BiFunction<Row, RowMetadata, Long> totalMapper = (row, meta) -> {
        return row.get("total", Long.class);
    };

    @Override
    public Mono<Endpoint> updateEndpoint(Tenant tenant, Project project, Endpoint endpoint) {
        return this.databaseClient
                .sql("""
                        update s_system.endpoint set 
                        name = :name,
                        description = :description, 
                        metadata = :metadata,
                        replicas = :replicas,
                        labels = :labels,
                        updated = :updated
                        where tenant_id = :tenant_id and project_id = :project_id and id = :id
                        """)
                .bind("name", fromOrEmpty(endpoint.getName(), String.class))
                .bind("description", fromOrEmpty(endpoint.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, endpoint.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("replicas", fromOrEmpty(endpoint.getReplicas(), Integer.class))
                // Labels are edited from the console (2026-11-05): before, PATCH /labels returned 200 without writing anything.
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, endpoint.getLabels(), new TypeReference<>() {
                }), String.class))
                .bind("updated", endpoint.getUpdated())
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId())
                .bind("id", endpoint.getId())
                .fetch().rowsUpdated()
                // Debt 29: zero rows written = the resource is no longer there (or out of scope) → 404, not 200.
                .flatMap(NothingWrittenException.atLeastOne(endpoint, () -> StandardErrorCodes.ENDPOINT_NOT_FOUND.getError(endpoint.getId())))
                ;
    }

    @Override
    public Mono<Endpoint> createEndpoint(Tenant tenant, Project project, Endpoint endpoint) {
        return this.databaseClient
                .sql("""
                        insert into s_system.endpoint (
                            id, 
                            tenant_id, 
                            project_id, 
                            created, 
                            name, 
                            description, 
                            owner, 
                            type, 
                            version, 
                            updated,
                            device_id,
                            infrastructure_id,
                            instance_type,
                            uri,
                            labels,
                            metadata,
                            model_id,
                            model_version,
                            replicas
                        ) values (
                            :id, 
                            :tenant_id, 
                            :project_id, 
                            :created, 
                            :name, 
                            :description, 
                            :owner, 
                            :type, 
                            :version, 
                            :updated,
                            :device_id,
                            :infrastructure_id,
                            :instance_type,
                            :uri,
                            :labels,
                            :metadata,
                            :model_id,
                            :model_version,
                            :replicas
                        )
                        """)
                .bind("id", endpoint.getId())
                .bind("tenant_id", tenant.getId())
                .bind("created", endpoint.getCreated())
                .bind("name", endpoint.getName())
                .bind("description", fromOrEmpty(endpoint.getDescription(), String.class))
                .bind("owner", endpoint.getOwner())
                .bind("version", endpoint.getVersion())
                .bind("type", endpoint.getType())
                .bind("infrastructure_id", fromOrEmpty(endpoint.getInfrastructureId(), String.class))
                .bind("device_id", fromOrEmpty(endpoint.getDeviceId(), String.class))
                .bind("instance_type", endpoint.getInstanceType())
                .bind("project_id", project.getId())
                .bind("uri", fromOrEmpty(JsonUtils.toJson(this.objectMapper, endpoint.getUri(), new TypeReference<>() {
                }), String.class))
                .bind("updated", endpoint.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, endpoint.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, endpoint.getLabels(), new TypeReference<>() {
                }), String.class))
                .bind("model_id", fromOrEmpty(endpoint.getModelId(), String.class))
                .bind("model_version", fromOrEmpty(endpoint.getModelVersion(), String.class))
                .bind("replicas", fromOrEmpty(endpoint.getReplicas(), Integer.class))
                .then()
                .thenReturn(endpoint);
    }

    @Override
    public Mono<Void> deleteEndpoint(Tenant tenant, Project project, Endpoint endpoint) {
        return this.databaseClient
                .sql("delete from s_system.endpoint where tenant_id = :tenant_id and project_id = :project_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId())
                .bind("id", endpoint.getId())
                .fetch().rowsUpdated()
                // Debt 29: zero rows deleted = nothing happened → 404, not 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.ENDPOINT_NOT_FOUND.getError(endpoint.getId())));
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Page<Endpoint>> findEndpoints(Tenant tenant, Project project, Pageable pageable) {
        String resultsSql = "select * from s_system.endpoint where tenant_id = :tenant_id and project_id = :project_id limit :limit offset :offset";
        String countSql = "select count(*) as total from s_system.endpoint where tenant_id = :tenant_id and project_id = :project_id";
        return Mono.zip(
                        this.databaseClient
                                .sql(resultsSql)
                                .bind("tenant_id", tenant.getId())
                                .bind("project_id", project.getId())
                                .bind("limit", pageable.getPageSize())
                                .bind("offset", pageable.getOffset())
                                .map(this.endpointMapper)
                                .all()
                                .collectList(),
                        this.databaseClient
                                .sql(countSql)
                                .bind("tenant_id", tenant.getId())
                                .bind("project_id", project.getId())
                                .map(this.totalMapper)
                                .one()
                )
                .map(r -> new PageImpl<>(r.getT1(), pageable, r.getT2())); // TODO
    }

    @Override
    public Flux<Endpoint> findAllEndpoints(Tenant tenant) {
        String resultsSql = "select * from s_system.endpoint where tenant_id = :tenant_id";
        return this.databaseClient
                .sql(resultsSql)
                .bind("tenant_id", tenant.getId())
                .map(this.endpointMapper)
                .all();
    }

    @Transactional(readOnly = true)
    public Mono<Endpoint> findEndpointById(Tenant tenant, Project project, String id) {
        return this.databaseClient
                .sql("select * from s_system.endpoint where tenant_id = :tenant_id and project_id = :project_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("project_id", project.getId())
                .bind("id", id)
                .map(this.endpointMapper)
                .one();
    }

    @Transactional(readOnly = true)
    public Mono<Endpoint> findEndpointById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_system.endpoint where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.endpointMapper)
                .one();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<String> findProjectIdOfEndpoint(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select project_id from s_system.endpoint where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(row -> row.get("project_id", String.class))
                .one();
    }
}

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
import graal.systems.system.Graph;
import graal.systems.system.adapter.GraphRepositoryAdapter;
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
public class R2dbcGraphRepositoryAdapterImpl implements GraphRepositoryAdapter {

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    public BiFunction<Row, RowMetadata, Graph> graphMapper = (row, meta) -> {
        Graph graph = new Graph();
        graph.setId(row.get("id", String.class));
        graph.setUpdated(row.get("updated", Instant.class));
        graph.setCreated(row.get("created", Instant.class));
        graph.setName(row.get("name", String.class));
        graph.setDescription(row.get("description", String.class));
        graph.setOwner(row.get("owner", String.class));
        graph.setType(row.get("type", String.class));

        graph.setVersion(row.get("version", String.class));
        graph.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        return graph;
    };

    public BiFunction<Row, RowMetadata, Long> totalMapper = (row, meta) -> {
        return row.get("total", Long.class);
    };

    @Override
    public Mono<Graph> updateGraph(Tenant tenant, Graph graph) {
        return this.databaseClient
                .sql("""
                        update s_system.graph set 
                        name = :name,
                        description = :description, 
                        metadata = :metadata,
                        updated = :updated
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("name", fromOrEmpty(graph.getName(), String.class))
                .bind("description", fromOrEmpty(graph.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, graph.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("updated", graph.getUpdated())
                .bind("tenant_id", tenant.getId())
                .bind("id", graph.getId())
                .fetch().rowsUpdated()
                // Debt 29: zero rows written = the resource is no longer there (or out of scope) → 404, not 200.
                .flatMap(NothingWrittenException.atLeastOne(graph, () -> StandardErrorCodes.GRAPH_NOT_FOUND.getError(graph.getId())))
                ;
    }

    @Override
    public Mono<Graph> createGraph(Tenant tenant, Graph graph) {
        return this.databaseClient
                .sql("""
                        insert into s_system.graph (
                            id, 
                            tenant_id, 
                            created, 
                            name, 
                            description, 
                            owner, 
                            type, 
                            version, 
                            updated,
                            metadata
                        ) values (
                            :id, 
                            :tenant_id, 
                            :created, 
                            :name, 
                            :description, 
                            :owner, 
                            :type, 
                            :version, 
                            :updated,
                            :metadata
                        )
                        """)
                .bind("id", graph.getId())
                .bind("tenant_id", tenant.getId())
                .bind("created", graph.getCreated())
                .bind("name", graph.getName())
                .bind("description", fromOrEmpty(graph.getDescription(), String.class))
                .bind("owner", graph.getOwner())
                .bind("type", graph.getType())
                .bind("version", fromOrEmpty(graph.getVersion(), String.class))
                .bind("updated", graph.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, graph.getMetadata(), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(graph);
    }

    @Override
    public Mono<Void> deleteGraph(Tenant tenant, Graph graph) {
        return this.databaseClient
                .sql("delete from s_system.graph where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", graph.getId())
                .fetch().rowsUpdated()
                // Debt 29: zero rows deleted = nothing happened → 404, not 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.GRAPH_NOT_FOUND.getError(graph.getId())));
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Page<Graph>> findGraphs(Tenant tenant, Pageable pageable, Optional<String> owner, Optional<String> type) {
        // BOUND filters, never concatenated into the SQL (SQL injection found on 2026-10-06).
        java.util.Map<String, Object> filters = new java.util.HashMap<>();
        String resultsSql = "select * from s_system.graph where tenant_id = :tenant_id";
        String countSql = "select count(*) as total from s_system.graph where tenant_id = :tenant_id";
        if (owner.isPresent()) {
            resultsSql += " and owner = :f_owner";
            filters.put("f_owner", owner.get());
            countSql += " and owner = :f_owner";
        }
        if (type.isPresent()) {
            resultsSql += " and type = :f_type";
            filters.put("f_type", type.get());
            countSql += " and type = :f_type";
        }
        resultsSql += " order by created desc, id limit :limit offset :offset";
        return Mono.zip(
                        this.databaseClient
                                .sql(resultsSql)
                                .bindValues(filters)
                                .bind("tenant_id", tenant.getId())
                                .bind("limit", pageable.getPageSize())
                                .bind("offset", pageable.getOffset())
                                .map(this.graphMapper)
                                .all()
                                .collectList(),
                        this.databaseClient
                                .sql(countSql)
                                .bindValues(filters)
                                .bind("tenant_id", tenant.getId())
                                .map(this.totalMapper)
                                .one()
                )
                .map(r -> new PageImpl<>(r.getT1(), pageable, r.getT2())); // TODO
    }

    @Override
    public Flux<Graph> findAllGraphs(Tenant tenant) {
        String resultsSql = "select * from s_system.graph where tenant_id = :tenant_id";
        return this.databaseClient
                .sql(resultsSql)
                .bind("tenant_id", tenant.getId())
                .map(this.graphMapper)
                .all();
    }

    @Transactional(readOnly = true)
    public Mono<Graph> findGraphById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_system.graph where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.graphMapper)
                .one();
    }
}

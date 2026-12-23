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
import graal.systems.system.Stream;
import graal.systems.system.adapter.StreamRepositoryAdapter;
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
public class R2dbcStreamRepositoryAdapterImpl implements StreamRepositoryAdapter {

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    public BiFunction<Row, RowMetadata, Stream> streamMapper = (row, meta) -> {
        Stream stream = new Stream();
        stream.setId(row.get("id", String.class));
        stream.setUpdated(row.get("updated", Instant.class));
        stream.setCreated(row.get("created", Instant.class));
        stream.setName(row.get("name", String.class));
        stream.setDescription(row.get("description", String.class));
        stream.setInfrastructureId(row.get("infrastructure_id", String.class));
        stream.setIdentityId(row.get("identity_id", String.class));
//        stream.setInstanceType(row.get("instance_type", String.class));
        stream.setOwner(row.get("owner", String.class));
        stream.setType(row.get("type", String.class));
        stream.setPassword(row.get("password", String.class));
        stream.setUsername(row.get("username", String.class));

        stream.setVersion(row.get("version", String.class));
//        stream.setType(row.get("type", String.class));
        stream.setOptions(JsonUtils.parseJson(getObjectMapper(), row.get("options", String.class), new TypeReference<>() {
        }));
        stream.setLabels(JsonUtils.parseJson(getObjectMapper(), row.get("labels", String.class), new TypeReference<>() {
        }));
        stream.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        return stream;
    };

    public BiFunction<Row, RowMetadata, Long> totalMapper = (row, meta) -> row.get("total", Long.class);

    @Override
    public Mono<Stream> updateStream(Tenant tenant, Stream stream) {
        return this.databaseClient
                .sql("""
                        update s_system.stream set 
                        name = :name,
                        description = :description, 
                        username = :username, 
                        metadata = :metadata,
                        labels = :labels,
                        options = :options,
                        updated = :updated
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("name", stream.getName())
                // An EXTERNAL stream has neither options nor, without authentication, a credential ID (ADR 0096, 2026-10-27).
                .bind("username", fromOrEmpty(stream.getUsername(), String.class))
                .bind("description", fromOrEmpty(stream.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, stream.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("options", fromOrEmpty(JsonUtils.toJson(this.objectMapper, stream.getOptions(), new TypeReference<>() {
                }), String.class))
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, stream.getLabels(), new TypeReference<>() {
                }), String.class))
                .bind("updated", stream.getUpdated())
                .bind("tenant_id", tenant.getId())
                .bind("id", stream.getId())
                .fetch().rowsUpdated()
                // Debt 29: zero rows written = the resource is no longer there (or out of scope) → 404, not 200.
                .flatMap(NothingWrittenException.atLeastOne(stream, () -> StandardErrorCodes.STREAM_NOT_FOUND.getError(stream.getId())))
                ;
    }

    @Override
    public Mono<Stream> createStream(Tenant tenant, Stream stream) {
        return this.databaseClient
                .sql("""
                        insert into s_system.stream (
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
                            metadata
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
                            :metadata
                        )
                        """)
                .bind("id", stream.getId())
                .bind("tenant_id", tenant.getId())
                .bind("created", stream.getCreated())
                .bind("name", stream.getName())
                .bind("description", fromOrEmpty(stream.getDescription(), String.class))
                .bind("owner", stream.getOwner())
                .bind("type", stream.getType())
                .bind("version", stream.getVersion())
//                .bind("type", stream.getType())
                // An EXTERNAL stream has neither infrastructure nor options, and without authentication neither credential nor
                // password: a `bind(null)` came out as a 500 "Value must not be null" (ADR 0096, 2026-10-27,
                // DataResourceRightsContextTest) — columns relaxed by job-updates-2026-10-27-flux-externe.
                .bind("infrastructure_id", fromOrEmpty(stream.getInfrastructureId(), String.class))
                .bind("username", fromOrEmpty(stream.getUsername(), String.class))
                .bind("password", fromOrEmpty(stream.getPassword(), String.class))
                .bind("options", fromOrEmpty(JsonUtils.toJson(this.objectMapper, stream.getOptions(), new TypeReference<>() {
                }), String.class))
                .bind("identity_id", stream.getIdentityId())
                .bind("updated", stream.getUpdated())
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, stream.getLabels(), new TypeReference<>() {
                }), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, stream.getMetadata(), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(stream);
    }

    @Override
    public Mono<Void> deleteStream(Tenant tenant, Stream stream) {
        return this.databaseClient
                .sql("delete from s_system.stream where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", stream.getId())
                .fetch().rowsUpdated()
                // Debt 29: zero rows deleted = nothing happened → 404, not 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.STREAM_NOT_FOUND.getError(stream.getId())));
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Page<Stream>> findStreams(Tenant tenant, Pageable pageable) {
        String resultsSql = "select * from s_system.stream where tenant_id = :tenant_id limit :limit offset :offset";
        String countSql = "select count(*) as total from s_system.stream where tenant_id = :tenant_id";
        return Mono.zip(
                        this.databaseClient
                                .sql(resultsSql)
                                .bind("tenant_id", tenant.getId())
                                .bind("limit", pageable.getPageSize())
                                .bind("offset", pageable.getOffset())
                                .map(this.streamMapper)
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
    public Flux<Stream> findAllStreams(Tenant tenant) {
        String resultsSql = "select * from s_system.stream where tenant_id = :tenant_id";
        return this.databaseClient
                .sql(resultsSql)
                .bind("tenant_id", tenant.getId())
                .map(this.streamMapper)
                .all();
    }

    @Transactional(readOnly = true)
    public Mono<Stream> findStreamById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_system.stream where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.streamMapper)
                .one();
    }
}

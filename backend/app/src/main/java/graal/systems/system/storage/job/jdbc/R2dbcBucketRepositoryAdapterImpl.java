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
import graal.systems.system.Bucket;
import graal.systems.system.adapter.BucketRepositoryAdapter;
import graal.systems.core.Tenant;
import graal.systems.core.json.JsonUtils;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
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
public class R2dbcBucketRepositoryAdapterImpl implements BucketRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, Bucket> mapper = (row, meta) -> {
        Bucket bucket = new Bucket();
        bucket.setId(row.get("id", String.class));
        bucket.setName(row.get("name", String.class));
        bucket.setDescription(row.get("description", String.class));
        bucket.setScope(row.get("scope", String.class));
        bucket.setUri(JsonUtils.parseJson(getObjectMapper(), row.get("uri", String.class), new TypeReference<>() {
        }));
        bucket.setCreated(row.get("created", Instant.class));
        bucket.setUpdated(row.get("updated", Instant.class));
        bucket.setLocked(row.get("locked", Boolean.class));
        bucket.setOwner(row.get("owner", String.class));
        bucket.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        bucket.setLabels(JsonUtils.parseJson(getObjectMapper(), row.get("labels", String.class), new TypeReference<>() {
        }));
        return bucket;
    };

    private final DatabaseClient databaseClient;

    @Getter
    private final ObjectMapper objectMapper;

    @Transactional(readOnly = true)
    @Override
    public Mono<Bucket> findBucketByBucketId(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_system.bucket where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(mapper)
                .one();
    }

    @Override
    public Flux<Bucket> findBucketsWithUserScope(Tenant tenant) {
        return this.databaseClient
                .sql("select * from s_system.bucket where tenant_id = :tenant_id  and scope = 'user' order by created desc")
                .bind("tenant_id", tenant.getId())
                .map(this.mapper)
                .all();
    }

    @Override
    public Mono<Bucket> createBucket(Tenant tenant, Bucket bucket) {
        return this.databaseClient
                .sql("""
                        insert into s_system.bucket (
                            id, 
                            name,
                            description,
                            tenant_id,
                            uri,
                            locked,
                            scope,
                            metadata,
                            labels,
                            owner,
                            created,
                            updated
                        ) values (
                            :id,
                            :name,
                            :description,
                            :tenant_id,
                            :uri,
                            :locked,
                            :scope,
                            :metadata,
                            :labels,
                            :owner,
                            :created,
                            :updated
                        )
                        """)
                .bind("id", bucket.getId())
                .bind("tenant_id", tenant.getId())
                .bind("locked", bucket.isLocked())
                .bind("scope", bucket.getScope())
                .bind("uri", JsonUtils.toJson(this.objectMapper, bucket.getUri(), new TypeReference<>() {
                }))
                .bind("created", bucket.getCreated())
                .bind("updated", bucket.getUpdated())
                .bind("name", bucket.getName())
                .bind("owner", fromOrEmpty(bucket.getOwner(), String.class))
                .bind("description", fromOrEmpty(bucket.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, bucket.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, bucket.getLabels(), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(bucket);
    }

    @Override
    public Mono<Void> deleteBucket(Tenant tenant, String id) {
        return this.databaseClient
                .sql("delete from s_system.bucket where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne supprimée = rien n'a eu lieu → 404, pas 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.BUCKET_NOT_FOUND.getError(id)));
    }

    @Override
    public Mono<Bucket> updateBucket(Tenant tenant, Bucket bucket) {
        return this.databaseClient
                .sql("""
                        update s_system.bucket set 
                        name = :name,
                        uri = :uri,
                        description = :description,
                        labels = :labels,
                        updated = :updated
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("id", bucket.getId())
                .bind("name", bucket.getName())
                .bind("description", fromOrEmpty(bucket.getDescription(), String.class))
                .bind("uri", JsonUtils.toJson(this.objectMapper, bucket.getUri(), new TypeReference<>() {
                }))
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, bucket.getLabels(), new TypeReference<>() {
                }), String.class))
                .bind("updated", bucket.getUpdated())
                .bind("tenant_id", tenant.getId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne écrite = la ressource n'est plus là (ou hors périmètre) → 404, pas 200.
                .flatMap(NothingWrittenException.atLeastOne(bucket, () -> StandardErrorCodes.BUCKET_NOT_FOUND.getError(bucket.getId())));
    }
}

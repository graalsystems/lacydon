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
import graal.systems.system.Style;
import graal.systems.system.adapter.StyleRepositoryAdapter;
import graal.systems.core.Metadata;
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
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcStyleRepositoryAdapterImpl implements StyleRepositoryAdapter {

    private final DatabaseClient databaseClient;

    public final BiFunction<Row, RowMetadata, Style> styleMapper = (row, meta) -> {
        Style style = new Style();
        style.setCreated(row.get("created", Instant.class));
        style.setUpdated(row.get("updated", Instant.class));
        Metadata metadata = JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        });
        style.setMetadata(metadata);
        return style;
    };

    @Getter
    private final ObjectMapper objectMapper;

    @Transactional(readOnly = true)
    @Override
    public Mono<String> findTenantIdByDomain(String host) {
        return this.databaseClient
                // Le CASE garde le cast hors des lignes qui ne nomment pas la cle (metadata est un texte
                // libre herite : une ligne non JSON ne doit pas faire echouer la recherche).
                .sql("""
                        select id from s_system.style
                        where case when metadata like '%"custom_domain"%'
                                   then lower(cast(metadata as jsonb)->>'custom_domain') = lower(:host)
                                   else false end
                        limit 1
                        """)
                .bind("host", host)
                .map((row, meta) -> row.get("id", String.class))
                .one();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<graal.systems.system.StyleLogo> findLogo(String tenantId) {
        return this.databaseClient
                .sql("select content_type, content, sha256, updated from s_system.style_logo where id = :id")
                .bind("id", tenantId)
                .map((row, meta) -> new graal.systems.system.StyleLogo(
                        row.get("content_type", String.class),
                        row.get("content", java.nio.ByteBuffer.class) == null ? new byte[0] : toBytes(row.get("content", java.nio.ByteBuffer.class)),
                        row.get("sha256", String.class),
                        row.get("updated", Instant.class)))
                .one();
    }

    private static byte[] toBytes(java.nio.ByteBuffer buffer) {
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        return bytes;
    }

    @Override
    public Mono<Void> saveLogo(Tenant tenant, graal.systems.system.StyleLogo logo) {
        return this.databaseClient
                .sql("""
                        INSERT INTO s_system.style_logo (id, content_type, content, sha256, updated)
                        VALUES (:id, :content_type, :content, :sha256, :updated)
                        ON CONFLICT ON CONSTRAINT pk_style_logo_id
                        DO UPDATE SET content_type = :content_type, content = :content, sha256 = :sha256, updated = :updated
                        """)
                .bind("id", tenant.getId())
                .bind("content_type", logo.contentType())
                .bind("content", java.nio.ByteBuffer.wrap(logo.content()))
                .bind("sha256", logo.sha256())
                .bind("updated", logo.updated())
                .then();
    }

    @Override
    public Mono<Void> deleteLogo(Tenant tenant) {
        return this.databaseClient.sql("delete from s_system.style_logo where id = :id")
                .bind("id", tenant.getId())
                .then();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Style> findStyle(Tenant tenant) {
        return this.databaseClient
                .sql("select * from s_system.style where id = :tenant_id")
                .bind("tenant_id", tenant.getId())
                .map(this.styleMapper)
                .one();
    }

    @Override
    public Mono<Style> updateStyle(Tenant tenant, Style style) {
        return this.databaseClient
                .sql("""
                        INSERT INTO s_system.style (id,created,updated,metadata)
                        VALUES(:id,:updated,:updated,:metadata)
                        ON CONFLICT ON CONSTRAINT pk_style_id
                        DO
                        UPDATE SET metadata = :metadata, updated = :updated
                        RETURNING *;
                        """)
                .bind("id", tenant.getId())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, style.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("updated", style.getUpdated())
                .map(this.styleMapper)
                .one()
                ;
    }
}

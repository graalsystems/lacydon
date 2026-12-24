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
import graal.systems.core.Field;
import graal.systems.core.Layer;
import graal.systems.core.Table;
import graal.systems.meta.adapter.FieldRepositoryAdapter;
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
import java.util.Set;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcFieldRepositoryAdapterImpl implements FieldRepositoryAdapter {
    public final BiFunction<Row, RowMetadata, Field> fieldMapper = (row, meta) -> {
        Field field = new Field();
        field.setId(row.get("id", String.class));
        field.setCreated(row.get("created", Instant.class));
        field.setUpdated(row.get("updated", Instant.class));
        field.setName(row.get("name", String.class));
        field.setDescription(row.get("description", String.class));
        field.setTechnicalName(row.get("technical_name", String.class));
        field.setNullable(row.get("nullable", Boolean.class));
        field.setType(row.get("type", String.class));
        field.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        field.setClassification(row.get("classification", String.class));
        field.setStatus(row.get("status", String.class));
        field.setDroppedAt(row.get("dropped_at", Instant.class));
        field.setTrinoType(row.get("trino_type", String.class));
        field.setPosition(row.get("position", Integer.class));
        field.setEngineFieldId(row.get("engine_field_id", Integer.class));
        field.setEngineFormerName(row.get("engine_former_name", String.class));
        field.setEngineRenamedAt(row.get("engine_renamed_at", Instant.class));
        if (meta.contains("tags_json")) {
            String tags = row.get("tags_json", String.class);
            field.setTags(tags == null ? null : JsonUtils.parseJson(getObjectMapper(), tags, new TypeReference<java.util.List<String>>() {
            }));
            String terms = row.get("terms_json", String.class);
            field.setGlossaryTerms(terms == null ? null : JsonUtils.parseJson(getObjectMapper(), terms,
                    new TypeReference<java.util.List<graal.systems.core.catalog.GlossaryTermRef>>() {
                    }));
        }
        return field;
    };

    /** A field and its links (tags, glossary terms), in one query (2026-10-19). */
    static final String SELECT = """
            select f.*,
                   (select json_agg(g.tag order by g.tag) from s_meta.field_tag g where g.field_id = f.id)::text as tags_json,
                   (select json_agg(json_build_object('id', gt.id, 'name', gt.name) order by gt.name)
                      from s_meta.field_glossary_term x join s_meta.glossary_term gt on gt.id = x.term_id where x.field_id = f.id)::text as terms_json
            from s_meta.field f
            """;
    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    @Override
    @Transactional
    public Mono<Field> createField(Tenant tenant, Layer layer, Database database, Table table, Field field) {
        return this.databaseClient
                .sql("""
                        insert into s_meta.field (
                            id, 
                            tenant_id,
                            table_id,
                            name,
                            type,
                            technical_name,
                            description, 
                            nullable, 
                            created, 
                            updated,
                            metadata,
                            classification,
                            status,
                            dropped_at,
                            trino_type,
                            position,
                            engine_field_id
                        ) values (
                            :id, 
                            :tenant_id, 
                            :table_id, 
                            :name,
                            :type,
                            :technical_name,
                            :description, 
                            :nullable, 
                            :created, 
                            :updated,
                            :metadata,
                            :classification,
                            :status,
                            :dropped_at,
                            :trino_type,
                            :position,
                            :engine_field_id
                        )
                        """)
                .bind("id", field.getId())
                .bind("tenant_id", tenant.getId())
                .bind("table_id", table.getId())
                .bind("type", field.getType())
                .bind("name", field.getName())
                .bind("technical_name", field.getTechnicalName())
                .bind("description", fromOrEmpty(field.getDescription(), String.class))
                .bind("nullable", field.getNullable())
                .bind("created", field.getCreated())
                .bind("updated", field.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, field.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("classification", fromOrEmpty(field.getClassification(), String.class))
                .bind("status", field.getStatus() == null ? "active" : field.getStatus())
                .bind("dropped_at", fromOrEmpty(field.getDroppedAt(), Instant.class))
                .bind("trino_type", fromOrEmpty(field.getTrinoType(), String.class))
                .bind("position", fromOrEmpty(field.getPosition(), Integer.class))
                .bind("engine_field_id", fromOrEmpty(field.getEngineFieldId(), Integer.class))
                .then()
                .then(writeLinks(tenant, field))
                .thenReturn(field);
    }

    /** Tags and terms of the field: replaced in full, terms bounded to the tenant. */
    private Mono<Void> writeLinks(Tenant tenant, Field field) {
        Instant now = field.getUpdated() == null ? Instant.now() : field.getUpdated();
        Mono<Void> clear = Flux.just("field_tag", "field_glossary_term")
                .concatMap(link -> this.databaseClient.sql("delete from s_meta." + link + " where tenant_id = :tenant_id and field_id = :field_id")
                        .bind("tenant_id", tenant.getId()).bind("field_id", field.getId()).fetch().rowsUpdated())
                .then();
        Flux<Long> tags = Flux.fromIterable(field.getTags() == null ? java.util.List.<String>of() : field.getTags())
                .concatMap(tag -> this.databaseClient.sql("""
                                insert into s_meta.field_tag(tenant_id, field_id, tag, created) values (:tenant_id, :field_id, :tag, :created)
                                on conflict do nothing""")
                        .bind("tenant_id", tenant.getId()).bind("field_id", field.getId()).bind("tag", tag).bind("created", now)
                        .fetch().rowsUpdated());
        Flux<Long> terms = Flux.fromIterable(field.getGlossaryTerms() == null ? java.util.List.<graal.systems.core.catalog.GlossaryTermRef>of() : field.getGlossaryTerms())
                .concatMap(term -> this.databaseClient.sql("""
                                insert into s_meta.field_glossary_term(tenant_id, field_id, term_id, created)
                                select :tenant_id, :field_id, gt.id, :created from s_meta.glossary_term gt
                                where gt.tenant_id = :tenant_id and gt.id = :term_id
                                on conflict do nothing""")
                        .bind("tenant_id", tenant.getId()).bind("field_id", field.getId()).bind("term_id", term.id()).bind("created", now)
                        .fetch().rowsUpdated());
        return clear.thenMany(tags).thenMany(terms).then();
    }

    @Override
    public Mono<Field> updateTechnical(Tenant tenant, Table table, Field field) {
        return this.databaseClient
                .sql("""
                        update s_meta.field set
                        type = :type,
                        trino_type = :trino_type,
                        nullable = :nullable,
                        position = :position,
                        engine_field_id = :engine_field_id,
                        status = :status,
                        dropped_at = :dropped_at,
                        updated = :updated
                        where tenant_id = :tenant_id and table_id = :table_id and id = :id
                        """)
                .bind("type", field.getType())
                .bind("trino_type", fromOrEmpty(field.getTrinoType(), String.class))
                .bind("nullable", field.getNullable() == null ? Boolean.TRUE : field.getNullable())
                .bind("position", fromOrEmpty(field.getPosition(), Integer.class))
                .bind("engine_field_id", fromOrEmpty(field.getEngineFieldId(), Integer.class))
                .bind("status", field.getStatus() == null ? "active" : field.getStatus())
                .bind("dropped_at", fromOrEmpty(field.getDroppedAt(), Instant.class))
                .bind("updated", field.getUpdated())
                .bind("tenant_id", tenant.getId())
                .bind("table_id", table.getId())
                .bind("id", field.getId())
                .fetch().rowsUpdated()
                .flatMap(rows -> rows > 0 ? Mono.just(field) : Mono.empty());
    }

    @Override
    public Mono<Void> renameTechnical(Tenant tenant, Table table, Field field, String technicalName,
                                      String formerName, Instant renamedAt) {
        return this.databaseClient
                .sql("""
                        update s_meta.field set
                        name = case when name = technical_name then :technical_name else name end,
                        technical_name = :technical_name,
                        engine_former_name = :former_name,
                        engine_renamed_at = :renamed_at
                        where tenant_id = :tenant_id and table_id = :table_id and id = :id
                        """)
                .bind("technical_name", technicalName)
                .bind("former_name", fromOrEmpty(formerName, String.class))
                .bind("renamed_at", fromOrEmpty(renamedAt, Instant.class))
                .bind("tenant_id", tenant.getId())
                .bind("table_id", table.getId())
                .bind("id", field.getId())
                .fetch().rowsUpdated()
                .then();
    }

    @Override
    public Mono<Void> raiseClassification(Tenant tenant, Table table, Field field, String classification, Set<String> lower, Instant now) {
        // Conditional: a classification a person set at this very moment is replaced only if it is lower.
        return this.databaseClient
                .sql("""
                        update s_meta.field set classification = :classification, updated = :updated
                        where tenant_id = :tenant_id and table_id = :table_id and id = :id
                        and (classification is null or classification = any(:lower))
                        """)
                .bind("classification", classification)
                .bind("updated", now)
                .bind("tenant_id", tenant.getId())
                .bind("table_id", table.getId())
                .bind("id", field.getId())
                .bind("lower", lower.toArray(new String[0]))
                .fetch().rowsUpdated()
                .then();
    }

    @Override
    public Mono<Void> deleteFieldByIdOrName(Tenant tenant, Layer layer, Database database, Table table, String idOrName) {
        return this.databaseClient
                .sql("delete from s_meta.field where tenant_id = :tenant_id and table_id = :table_id and (technical_name = :name OR id = :id)")
                .bind("tenant_id", tenant.getId())
                .bind("table_id", table.getId())
                .bind("name", idOrName)
                .bind("id", idOrName)
                .fetch().rowsUpdated()
                // Debt 29: zero rows deleted = nothing happened → 404, not 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.FIELD_NOT_FOUND.getError(idOrName)));
    }

    @Override
    @Transactional
    public Mono<Field> updateField(Tenant tenant, Layer layer, Database database, Table table, Field field) {
        return this.databaseClient
                .sql("""
                        update s_meta.field set 
                        name = :name,
                        description = :description, 
                        metadata = :metadata,
                        classification = :classification,
                        updated = :updated
                        where tenant_id = :tenant_id and table_id = :table_id and id = :id
                        """)
                // Unadapted copy of updateTable until 2026-10-03: it wrote the values of the
                // TABLE and targeted `id = <table id>`, so it never touched the field — and returned
                // 200 with the requested value (WritesAreRealTest). The values of the field, and we count.
                .bind("name", field.getName())
                .bind("description", fromOrEmpty(field.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, field.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("classification", fromOrEmpty(field.getClassification(), String.class))
                .bind("updated", field.getUpdated())
                .bind("tenant_id", tenant.getId())
                .bind("table_id", table.getId())
                .bind("id", field.getId())
                .fetch()
                .rowsUpdated()
                .flatMap(rows -> rows > 0 ? writeLinks(tenant, field).thenReturn(field) : Mono.<Field>empty())
                ;
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Field> findFields(Tenant tenant, Layer layer, Database database, Table table) {
        String sql = SELECT + " where f.tenant_id = :tenant_id and f.table_id = :table_id order by f.position nulls last, f.technical_name";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .bind("table_id", table.getId())
                .map(this.fieldMapper)
                .all();
    }

    @Override
    public Mono<Field> findFieldByIdOrName(Tenant tenant, Layer layer, Database database, Table table, String idOrName) {
        return this.databaseClient
                .sql(SELECT + " where f.tenant_id = :tenant_id and f.table_id = :table_id and (f.technical_name = :name OR f.id = :id)")
                .bind("tenant_id", tenant.getId())
                .bind("table_id", table.getId())
                .bind("name", idOrName)
                .bind("id", idOrName)
                .map(this.fieldMapper)
                .one();
    }
}

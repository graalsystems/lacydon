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

import graal.systems.security.rbac.GrantedResources;
import graal.systems.core.Database;
import graal.systems.core.Layer;
import graal.systems.core.Metadata;
import graal.systems.core.NothingWrittenException;
import graal.systems.core.Table;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.CatalogPrincipal;
import graal.systems.core.catalog.GlossaryTermRef;
import graal.systems.core.catalog.TableCertification;
import graal.systems.core.catalog.TableDirectory;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.extension.LakeColumn;
import graal.systems.core.extension.LakeTable;
import graal.systems.core.json.JsonUtils;
import graal.systems.meta.StandardErrorCodes;
import graal.systems.meta.TableSearchFacets;
import graal.systems.meta.TableSearchQuery;
import graal.systems.meta.TableSearchResult;
import graal.systems.meta.adapter.TableRepositoryAdapter;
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
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/**
 * The catalog tables ({@code s_meta."table"}), with their governance (2026-10-19): owner,
 * certification and engine reference in columns; stewards, tags and glossary terms in link
 * tables (cascading foreign keys), re-read through JSON aggregates in the same query.
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcTableRepositoryAdapterImpl implements TableRepositoryAdapter {

    /** A table and its governance links, in one query. */
    static final String SELECT = """
            select t.*,
                   (select json_agg(g.tag order by g.tag) from s_meta.table_tag g where g.table_id = t.id)::text as tags_json,
                   (select json_agg(json_build_object('type', s.principal_type, 'id', s.principal_id) order by s.principal_type, s.principal_id)
                      from s_meta.table_steward s where s.table_id = t.id)::text as stewards_json,
                   (select json_agg(json_build_object('id', gt.id, 'name', gt.name) order by gt.name)
                      from s_meta.table_glossary_term x join s_meta.glossary_term gt on gt.id = x.term_id where x.table_id = t.id)::text as terms_json
            from s_meta."table" t
            """;

    /** The EXACT expression of the GIN index {@code ix_table_search_fts} (changelog meta-updates-0.1). */
    static final String SEARCH_DOCUMENT =
            "to_tsvector('simple', coalesce(t.name, '') || ' ' || coalesce(t.technical_name, '') || ' ' || coalesce(t.description, ''))";

    static final int MAX_TERMS = 8;
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}_]+");

    public final BiFunction<Row, RowMetadata, Table> tableMapper = (row, meta) -> {
        Table table = new Table();
        table.setId(row.get("id", String.class));
        table.setCreated(row.get("created", Instant.class));
        table.setUpdated(row.get("updated", Instant.class));
        table.setName(row.get("name", String.class));
        table.setType(row.get("type", String.class));
        table.setFormat(row.get("format", String.class));
        table.setUri(row.get("uri", URI.class));
        table.setPublicUri(row.get("public_uri", URI.class));
        table.setDescription(row.get("description", String.class));
        table.setTechnicalName(row.get("technical_name", String.class));
        table.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        table.setStatus(row.get("status", String.class));
        table.setDroppedAt(row.get("dropped_at", Instant.class));
        table.setQualifiedName(row.get("qualified_name", String.class));
        String engineName = row.get("engine_name", String.class);
        if (engineName != null) {
            table.setEngine(new TableEngine(row.get("engine_catalog", String.class), row.get("engine_namespace", String.class), engineName));
        }
        table.setEngineMetadataLocation(row.get("engine_metadata_location", String.class));
        table.setEngineUuid(row.get("engine_uuid", String.class));
        table.setEngineFormerName(row.get("engine_former_name", String.class));
        table.setEngineRenamedAt(row.get("engine_renamed_at", Instant.class));
        table.setQualityStatus(row.get("quality_status", String.class));
        String properties = row.get("properties", String.class);
        if (properties != null) {
            table.setProperties(JsonUtils.parseJson(getObjectMapper(), properties, new TypeReference<Map<String, String>>() {
            }));
        }
        String ownerId = row.get("owner_id", String.class);
        if (ownerId != null) {
            table.setOwner(new CatalogPrincipal(row.get("owner_type", String.class), ownerId));
        }
        String certification = row.get("certification", String.class);
        if (certification != null) {
            table.setCertification(new TableCertification(certification, row.get("certification_note", String.class),
                    row.get("certified_by", String.class), row.get("certified_at", Instant.class)));
        }
        if (meta.contains("tags_json")) {
            table.setTags(list(row.get("tags_json", String.class), new TypeReference<List<String>>() {
            }));
            table.setStewards(list(row.get("stewards_json", String.class), new TypeReference<List<CatalogPrincipal>>() {
            }));
            table.setGlossaryTerms(list(row.get("terms_json", String.class), new TypeReference<List<GlossaryTermRef>>() {
            }));
        }
        return table;
    };

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    private <T> List<T> list(String json, TypeReference<List<T>> type) {
        if (json == null || json.isBlank()) {
            return null;
        }
        return JsonUtils.parseJson(this.objectMapper, json, type);
    }

    /** The quality status, copied from {@code metadata.quality_status} (the lineage badge) for the facet. */
    static String quality(Table table) {
        Metadata metadata = table.getMetadata();
        Object value = metadata == null ? null : metadata.any().get("quality_status");
        if (value == null) {
            return null;
        }
        String q = String.valueOf(value).toLowerCase(Locale.ROOT);
        return q.length() > 16 ? q.substring(0, 16) : q;
    }

    private String properties(Table table) {
        return table.getProperties() == null || table.getProperties().isEmpty() ? null : JsonUtils.toJson(this.objectMapper, table.getProperties(),
                new TypeReference<Map<String, String>>() {
                });
    }

    private String metadata(Table table) {
        return JsonUtils.toJson(this.objectMapper, table.getMetadata(), new TypeReference<>() {
        });
    }

    private static String status(Table table) {
        return table.getStatus() == null ? "active" : table.getStatus();
    }

    @Override
    @Transactional
    public Mono<Table> createTable(Tenant tenant, Layer layer, Database database, Table table) {
        TableEngine engine = table.getEngine();
        TableCertification certification = table.getCertification();
        return this.databaseClient
                .sql("""
                        insert into s_meta."table" (
                            id, tenant_id, database_id, name, type, format, uri, public_uri, technical_name, description,
                            created, updated, metadata, properties, status, dropped_at, qualified_name, engine_catalog,
                            engine_namespace, engine_name, engine_metadata_location, owner_type, owner_id, certification,
                            certification_note, certified_by, certified_at, quality_status, engine_uuid
                        ) values (
                            :id, :tenant_id, :database_id, :name, :type, :format, :uri, :public_uri, :technical_name, :description,
                            :created, :updated, :metadata, cast(:properties as jsonb), :status, :dropped_at, :qualified_name, :engine_catalog,
                            :engine_namespace, :engine_name, :engine_metadata_location, :owner_type, :owner_id, :certification,
                            :certification_note, :certified_by, :certified_at, :quality_status, :engine_uuid
                        )
                        """)
                .bind("id", table.getId())
                .bind("tenant_id", tenant.getId())
                .bind("database_id", database.getId())
                .bind("type", table.getType())
                .bind("name", table.getName())
                .bind("uri", table.getUri())
                .bind("public_uri", fromOrEmpty(table.getPublicUri(), URI.class))
                .bind("format", fromOrEmpty(table.getFormat(), String.class))
                .bind("technical_name", table.getTechnicalName())
                .bind("description", fromOrEmpty(table.getDescription(), String.class))
                .bind("created", table.getCreated())
                .bind("updated", table.getUpdated())
                .bind("metadata", fromOrEmpty(metadata(table), String.class))
                .bind("properties", fromOrEmpty(properties(table), String.class))
                .bind("status", status(table))
                .bind("dropped_at", fromOrEmpty(table.getDroppedAt(), Instant.class))
                .bind("qualified_name", fromOrEmpty(table.getQualifiedName(), String.class))
                .bind("engine_catalog", fromOrEmpty(engine == null ? null : engine.catalog(), String.class))
                .bind("engine_namespace", fromOrEmpty(engine == null ? null : engine.namespace(), String.class))
                .bind("engine_name", fromOrEmpty(engine == null ? null : engine.name(), String.class))
                .bind("engine_metadata_location", fromOrEmpty(table.getEngineMetadataLocation(), String.class))
                .bind("owner_type", fromOrEmpty(table.getOwner() == null ? null : table.getOwner().type(), String.class))
                .bind("owner_id", fromOrEmpty(table.getOwner() == null ? null : table.getOwner().id(), String.class))
                .bind("certification", fromOrEmpty(certification == null ? null : certification.status(), String.class))
                .bind("certification_note", fromOrEmpty(certification == null ? null : certification.note(), String.class))
                .bind("certified_by", fromOrEmpty(certification == null ? null : certification.by(), String.class))
                .bind("certified_at", fromOrEmpty(certification == null ? null : certification.at(), Instant.class))
                .bind("quality_status", fromOrEmpty(quality(table), String.class))
                .bind("engine_uuid", fromOrEmpty(table.getEngineUuid(), String.class))
                .then()
                .then(writeLinks(tenant, table))
                .thenReturn(table);
    }

    /** Stewards, tags and terms: replaced in full (the written list IS the state), terms bounded to the tenant. */
    private Mono<Void> writeLinks(Tenant tenant, Table table) {
        Instant now = table.getUpdated() == null ? Instant.now() : table.getUpdated();
        Mono<Void> clear = Flux.just("table_tag", "table_steward", "table_glossary_term")
                .concatMap(link -> this.databaseClient.sql("delete from s_meta." + link + " where tenant_id = :tenant_id and table_id = :table_id")
                        .bind("tenant_id", tenant.getId()).bind("table_id", table.getId()).fetch().rowsUpdated())
                .then();
        Flux<Long> tags = Flux.fromIterable(table.getTags() == null ? List.of() : table.getTags())
                .concatMap(tag -> this.databaseClient.sql("""
                                insert into s_meta.table_tag(tenant_id, table_id, tag, created) values (:tenant_id, :table_id, :tag, :created)
                                on conflict do nothing""")
                        .bind("tenant_id", tenant.getId()).bind("table_id", table.getId()).bind("tag", tag).bind("created", now)
                        .fetch().rowsUpdated());
        Flux<Long> stewards = Flux.fromIterable(table.getStewards() == null ? List.of() : table.getStewards())
                .concatMap(s -> this.databaseClient.sql("""
                                insert into s_meta.table_steward(tenant_id, table_id, principal_type, principal_id, created)
                                values (:tenant_id, :table_id, :principal_type, :principal_id, :created) on conflict do nothing""")
                        .bind("tenant_id", tenant.getId()).bind("table_id", table.getId()).bind("principal_type", s.type())
                        .bind("principal_id", s.id()).bind("created", now)
                        .fetch().rowsUpdated());
        Flux<Long> terms = Flux.fromIterable(table.getGlossaryTerms() == null ? List.of() : table.getGlossaryTerms())
                .concatMap(term -> this.databaseClient.sql("""
                                insert into s_meta.table_glossary_term(tenant_id, table_id, term_id, created)
                                select :tenant_id, :table_id, gt.id, :created from s_meta.glossary_term gt
                                where gt.tenant_id = :tenant_id and gt.id = :term_id
                                on conflict do nothing""")
                        .bind("tenant_id", tenant.getId()).bind("table_id", table.getId()).bind("term_id", term.id()).bind("created", now)
                        .fetch().rowsUpdated());
        return clear.thenMany(tags).thenMany(stewards).thenMany(terms).then();
    }

    @Override
    public Mono<Void> deleteTableByIdOrName(Tenant tenant, Layer layer, Database database, String idOrName) {
        return this.databaseClient
                .sql("delete from s_meta.\"table\" where tenant_id = :tenant_id and database_id = :database_id and (technical_name = :name OR id = :id)")
                .bind("tenant_id", tenant.getId())
                .bind("database_id", database.getId())
                .bind("name", idOrName)
                .bind("id", idOrName)
                .fetch().rowsUpdated()
                // Debt 29: zero rows deleted = nothing happened → 404, not 202. Fields and links: cascade.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.TABLE_NOT_FOUND.getError(idOrName)));
    }

    @Override
    @Transactional
    public Mono<Table> updateTable(Tenant tenant, Layer layer, Database database, Table table) {
        TableCertification certification = table.getCertification();
        return this.databaseClient
                .sql("""
                        update s_meta."table" set
                        name = :name,
                        description = :description,
                        uri = :uri,
                        format = :format,
                        metadata = :metadata,
                        updated = :updated,
                        owner_type = :owner_type,
                        owner_id = :owner_id,
                        certification = :certification,
                        certification_note = :certification_note,
                        certified_by = :certified_by,
                        certified_at = :certified_at,
                        quality_status = :quality_status
                        where tenant_id = :tenant_id and database_id = :database_id and id = :id
                        """)
                .bind("name", table.getName())
                .bind("uri", table.getUri())
                .bind("description", fromOrEmpty(table.getDescription(), String.class))
                .bind("format", fromOrEmpty(table.getFormat(), String.class))
                .bind("metadata", fromOrEmpty(metadata(table), String.class))
                .bind("updated", table.getUpdated())
                .bind("owner_type", fromOrEmpty(table.getOwner() == null ? null : table.getOwner().type(), String.class))
                .bind("owner_id", fromOrEmpty(table.getOwner() == null ? null : table.getOwner().id(), String.class))
                .bind("certification", fromOrEmpty(certification == null ? null : certification.status(), String.class))
                .bind("certification_note", fromOrEmpty(certification == null ? null : certification.note(), String.class))
                .bind("certified_by", fromOrEmpty(certification == null ? null : certification.by(), String.class))
                .bind("certified_at", fromOrEmpty(certification == null ? null : certification.at(), Instant.class))
                .bind("quality_status", fromOrEmpty(quality(table), String.class))
                .bind("tenant_id", tenant.getId())
                .bind("database_id", database.getId())
                .bind("id", table.getId())
                .fetch().rowsUpdated()
                // Debt 29: zero rows written = the resource is no longer there (or out of scope) → 404, not 200.
                .flatMap(NothingWrittenException.atLeastOne(table, () -> StandardErrorCodes.TABLE_NOT_FOUND.getError(table.getId())))
                .flatMap(t -> writeLinks(tenant, t).thenReturn(t));
    }

    @Override
    public Mono<Table> updateTechnical(Tenant tenant, Database database, Table table) {
        TableEngine engine = table.getEngine();
        return this.databaseClient
                .sql("""
                        update s_meta."table" set
                        format = :format,
                        uri = :uri,
                        properties = cast(:properties as jsonb),
                        qualified_name = :qualified_name,
                        engine_catalog = :engine_catalog,
                        engine_namespace = :engine_namespace,
                        engine_name = :engine_name,
                        engine_metadata_location = :engine_metadata_location,
                        engine_uuid = :engine_uuid,
                        status = :status,
                        dropped_at = :dropped_at,
                        metadata = :metadata,
                        updated = :updated
                        where tenant_id = :tenant_id and database_id = :database_id and id = :id
                        """)
                .bind("format", fromOrEmpty(table.getFormat(), String.class))
                .bind("uri", table.getUri())
                .bind("properties", fromOrEmpty(properties(table), String.class))
                .bind("qualified_name", fromOrEmpty(table.getQualifiedName(), String.class))
                .bind("engine_catalog", fromOrEmpty(engine == null ? null : engine.catalog(), String.class))
                .bind("engine_namespace", fromOrEmpty(engine == null ? null : engine.namespace(), String.class))
                .bind("engine_name", fromOrEmpty(engine == null ? null : engine.name(), String.class))
                .bind("engine_metadata_location", fromOrEmpty(table.getEngineMetadataLocation(), String.class))
                .bind("engine_uuid", fromOrEmpty(table.getEngineUuid(), String.class))
                .bind("status", status(table))
                .bind("dropped_at", fromOrEmpty(table.getDroppedAt(), Instant.class))
                .bind("metadata", fromOrEmpty(metadata(table), String.class))
                .bind("updated", table.getUpdated())
                .bind("tenant_id", tenant.getId())
                .bind("database_id", database.getId())
                .bind("id", table.getId())
                .fetch().rowsUpdated()
                .flatMap(NothingWrittenException.atLeastOne(table, () -> StandardErrorCodes.TABLE_NOT_FOUND.getError(table.getId())));
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Table> findTables(Tenant tenant, Layer layer, Database database) {
        return this.databaseClient
                .sql(SELECT + " where t.tenant_id = :tenant_id and t.database_id = :database_id order by t.technical_name")
                .bind("tenant_id", tenant.getId())
                .bind("database_id", database.getId())
                .map(this.tableMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Table> findVisibleTables(Tenant tenant, Layer layer, Database database, java.util.Set<String> resourceIds) {
        if (resourceIds.isEmpty()) {
            return Flux.empty();
        }
        return this.databaseClient
                .sql(SELECT + " where t.tenant_id = :tenant_id and t.database_id = :database_id and t.id = any(:ids) order by t.technical_name")
                .bind("tenant_id", tenant.getId())
                .bind("database_id", database.getId())
                .bind("ids", resourceIds.toArray(new String[0]))
                .map(this.tableMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<TableEngine> findEngineTables(Tenant tenant, GrantedResources granted) {
        if (granted.isEmpty()) {
            return Flux.empty();
        }
        return engineTables("""
                select t.engine_catalog, t.engine_namespace, t.engine_name
                """, tenant, granted, "")
                .map((row, meta) -> new TableEngine(row.get("engine_catalog", String.class), row.get("engine_namespace", String.class),
                        row.get("engine_name", String.class))).all();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Boolean> existsEngineTable(Tenant tenant, TableEngine table, GrantedResources granted) {
        if (granted.isEmpty() || table.catalog() == null || table.namespace() == null || table.name() == null) {
            return Mono.just(false);
        }
        return engineTables("select 1", tenant, granted,
                " and t.engine_catalog = :catalog and t.engine_namespace = :namespace and t.engine_name = :name limit 1")
                .bind("catalog", table.catalog())
                .bind("namespace", table.namespace())
                .bind("name", table.name())
                .map((row, meta) -> true)
                .first()
                .defaultIfEmpty(false);
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<LakeTable> findKnownTable(Tenant tenant, TableEngine table) {
        if (table.catalog() == null || table.namespace() == null || table.name() == null) {
            return Mono.empty();
        }
        // The active row first: it gives the identifier. The columns of every row count.
        return this.databaseClient.sql("""
                        select t.id, t.engine_uuid, coalesce(f.technical_name, f.name) as column_name,
                               coalesce(f.trino_type, f.type) as column_type, f.classification, f.engine_field_id
                        from s_meta."table" t
                        left join s_meta.field f on f.tenant_id = t.tenant_id and f.table_id = t.id
                        where t.tenant_id = :tenant_id and t.engine_catalog = :catalog and t.engine_namespace = :namespace
                        and t.engine_name = :name
                        order by case when t.status = 'active' then 0 else 1 end, t.created, t.id, f.position, column_name
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("catalog", table.catalog())
                .bind("namespace", table.namespace())
                .bind("name", table.name())
                .map((row, meta) -> new KnownColumn(row.get("id", String.class), row.get("engine_uuid", String.class),
                        row.get("column_name", String.class), row.get("column_type", String.class),
                        row.get("classification", String.class), row.get("engine_field_id", Integer.class)))
                .all()
                .collectList()
                .filter(rows -> !rows.isEmpty())
                .map(rows -> new LakeTable(rows.getFirst().tableId(), table, rows.stream()
                        .filter(row -> row.name() != null)
                        .map(row -> new LakeColumn(row.name(), row.type(), row.classification(), true, row.fieldId()))
                        .distinct()
                        .toList(), rows.getFirst().uuid()));
    }

    private record KnownColumn(String tableId, String uuid, String name, String type, String classification, Integer fieldId) {
    }

    @Override
    public Flux<TableDirectory> findSharing(Tenant tenant, TableEngine table, String place) {
        // A table keeps its files at its location, and where its write paths say: the properties of an Iceberg table.
        return this.databaseClient.sql("""
                        with known as (
                            select t.engine_name as name, rtrim(replace(l.location, 's3a://', 's3://'), '/') || '/' as directory
                            from s_meta."table" t
                            cross join lateral unnest(array[t.uri, t.properties ->> 'write.data.path',
                                t.properties ->> 'write.metadata.path', t.properties ->> 'write.object-storage.path',
                                t.properties ->> 'write.folder-storage.path']) as l(location)
                            where t.tenant_id = :tenant_id and t.engine_catalog = :catalog and t.engine_namespace = :namespace
                            and l.location is not null),
                        place as (
                            select directory from known where name = :name
                            union select cast(:place as text))
                        select distinct k.name, k.directory from known k
                        where k.name <> :name and exists (select 1 from place p
                            where starts_with(k.directory, p.directory) or starts_with(p.directory, k.directory))
                        order by k.name, k.directory
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("catalog", table.catalog())
                .bind("namespace", table.namespace())
                .bind("name", table.name())
                .bind("place", fromOrEmpty(place, String.class))
                .map((row, meta) -> new TableDirectory(new TableEngine(table.catalog(), table.namespace(),
                        row.get("name", String.class)), row.get("directory", String.class)))
                .all();
    }

    /** The queryable engine tables of the granted tables: the one definition of "readable by the engine". */
    private DatabaseClient.GenericExecuteSpec engineTables(String select, Tenant tenant, GrantedResources granted, String and) {
        DatabaseClient.GenericExecuteSpec spec = this.databaseClient.sql(select + """
                 from s_meta."table" t
                join s_meta.database d on d.tenant_id = t.tenant_id and d.id = t.database_id
                where t.tenant_id = :tenant_id and t.status = 'active' and t.engine_catalog is not null
                and t.engine_namespace is not null and t.engine_name is not null
                """ + (granted.all() ? "" : " and (t.id = any(:ids) or d.id = any(:ids) or d.layer_id = any(:ids))") + and)
                .bind("tenant_id", tenant.getId());
        return granted.all() ? spec : spec.bind("ids", granted.ids().toArray(new String[0]));
    }

    @Override
    public Mono<Table> findTableByIdOrName(Tenant tenant, Layer layer, Database database, String idOrName) {
        return this.databaseClient
                .sql(SELECT + " where t.tenant_id = :tenant_id and t.database_id = :database_id and (t.technical_name = :name OR t.id = :id)")
                .bind("tenant_id", tenant.getId())
                .bind("database_id", database.getId())
                .bind("name", idOrName)
                .bind("id", idOrName)
                .map(this.tableMapper)
                .one();
    }

    @Override
    public Mono<Table> findTableById(Tenant tenant, Database database, String id) {
        return this.databaseClient
                .sql(SELECT + " where t.tenant_id = :tenant_id and t.database_id = :database_id and t.id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("database_id", database.getId())
                .bind("id", id)
                .map(this.tableMapper)
                .one();
    }

    // --- search (F5.3, redone on 2026-10-19) ----------------------------------------------------

    /** {@code "Prévisions ventes"} → {@code "prévisions:* & ventes:*"}; nothing searchable → empty string (ADR 0043). */
    static String tsquery(String query) {
        List<String> terms = new ArrayList<>();
        Matcher matcher = WORD.matcher(query == null ? "" : query);
        while (matcher.find() && terms.size() < MAX_TERMS) {
            terms.add(matcher.group().toLowerCase(Locale.ROOT) + ":*");
        }
        return String.join(" & ", terms);
    }

    /** The {@code ILIKE} pattern of a substring, metacharacters escaped (the default escape is {@code \}). */
    static String pattern(String query) {
        String trimmed = query == null ? "" : query.strip();
        return "%" + trimmed.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }

    /** The SQL of a search: FIXED fragments, each value bound as a parameter; never the input in the text. */
    record SearchSql(String candidates, Map<String, Object> parameters, boolean text) {
    }

    static SearchSql candidates(Tenant tenant, TableSearchQuery query) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("tenant_id", tenant.getId());
        StringBuilder where = new StringBuilder("t.tenant_id = :tenant_id");
        if (!query.readable().all()) {
            p.put("readable", query.readable().ids().toArray(new String[0]));
            where.append(" and (t.id = any(:readable) or d.id = any(:readable) or l.id = any(:readable))");
        }
        String search = query.search() == null ? "" : query.search().strip();
        String ts = tsquery(search);
        String rank = "0";
        boolean text = !search.isEmpty();
        if (text) {
            p.put("pattern", pattern(search));
            StringBuilder match = new StringBuilder("(");
            if (!ts.isEmpty()) {
                p.put("tsquery", ts);
                match.append(SEARCH_DOCUMENT).append(" @@ to_tsquery('simple', :tsquery) or ");
                rank = "ts_rank(" + SEARCH_DOCUMENT + ", to_tsquery('simple', :tsquery))";
            }
            match.append("t.name ilike :pattern or t.technical_name ilike :pattern or coalesce(t.description, '') ilike :pattern")
                    .append(" or exists (select 1 from s_meta.field f where f.table_id = t.id and f.name ilike :pattern)")
                    .append(" or exists (select 1 from s_meta.table_tag g where g.table_id = t.id and g.tag ilike :pattern)")
                    .append(" or exists (select 1 from s_meta.table_glossary_term x join s_meta.glossary_term gt on gt.id = x.term_id")
                    .append(" where x.table_id = t.id and (gt.name ilike :pattern or coalesce(gt.synonyms, '') ilike :pattern)))");
            where.append(" and ").append(match);
        }
        if (!query.includeDropped()) {
            where.append(" and t.status <> 'dropped'");
        }
        if (notBlank(query.layer())) {
            p.put("f_layer", query.layer().strip());
            where.append(" and l.technical_name = :f_layer");
        }
        if (notBlank(query.format())) {
            p.put("f_format", query.format().strip().toLowerCase(Locale.ROOT));
            where.append(" and lower(t.format) = :f_format");
        }
        if (notBlank(query.tag())) {
            p.put("f_tag", query.tag().strip().toLowerCase(Locale.ROOT));
            where.append(" and exists (select 1 from s_meta.table_tag g where g.table_id = t.id and g.tag = :f_tag)");
        }
        if (notBlank(query.owner())) {
            String owner = query.owner().strip();
            int colon = owner.indexOf(':');
            p.put("f_owner_type", colon > 0 ? owner.substring(0, colon) : "user");
            p.put("f_owner_id", colon > 0 ? owner.substring(colon + 1) : owner);
            where.append(" and t.owner_type = :f_owner_type and t.owner_id = :f_owner_id");
        }
        if (notBlank(query.certification())) {
            p.put("f_certification", query.certification().strip());
            where.append(" and coalesce(t.certification, 'none') = :f_certification");
        }
        if (notBlank(query.quality())) {
            p.put("f_quality", query.quality().strip());
            where.append(" and t.quality_status = :f_quality");
        }
        if (notBlank(query.classification())) {
            p.put("f_classification", query.classification().strip());
            where.append(" and exists (select 1 from s_meta.field f where f.table_id = t.id and f.status = 'active' and f.classification = :f_classification)");
        }
        if (notBlank(query.column())) {
            p.put("f_column", pattern(query.column()));
            where.append(" and exists (select 1 from s_meta.field f where f.table_id = t.id and f.name ilike :f_column)");
        }
        String cte = "with cand as (select t.id as table_id, t.database_id, d.layer_id, l.technical_name as layer, "
                + "d.technical_name as database_name, t.technical_name as table_name, t.description, t.format, t.status, "
                + "t.qualified_name, t.owner_type, t.owner_id, coalesce(t.certification, 'none') as certification, t.quality_status, "
                + "t.updated, " + rank + " as rank "
                + "from s_meta.\"table\" t "
                + "join s_meta.database d on d.tenant_id = t.tenant_id and d.id = t.database_id "
                + "join s_meta.layer l on l.tenant_id = d.tenant_id and l.id = d.layer_id "
                + "where " + where + ") ";
        return new SearchSql(cte, p, text);
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    private DatabaseClient.GenericExecuteSpec bind(DatabaseClient.GenericExecuteSpec spec, Map<String, Object> parameters) {
        for (Map.Entry<String, Object> e : parameters.entrySet()) {
            spec = spec.bind(e.getKey(), e.getValue());
        }
        return spec;
    }

    @Override
    public Flux<TableSearchResult> searchTables(Tenant tenant, TableSearchQuery query, int limit) {
        if (query.readable().isEmpty()) {
            return Flux.empty();
        }
        SearchSql sql = candidates(tenant, query);
        Map<String, Object> parameters = new LinkedHashMap<>(sql.parameters());
        parameters.put("limit", limit);
        String matched = sql.text()
                ? "(select json_agg(distinct f.name) from s_meta.field f where f.table_id = c.table_id and f.name ilike :pattern)::text"
                : "null";
        String select = sql.candidates()
                + "select c.*, " + matched + " as matched_json, "
                + "(select json_agg(g.tag order by g.tag) from s_meta.table_tag g where g.table_id = c.table_id)::text as tags_json, "
                + "(select json_agg(distinct f.classification) from s_meta.field f where f.table_id = c.table_id "
                + "and f.classification is not null and f.status = 'active')::text as classes_json "
                + "from cand c order by c.rank desc, c.updated desc nulls last, c.table_id limit :limit";
        return bind(this.databaseClient.sql(select), parameters)
                .map((row, meta) -> {
                    List<String> fields = list(row.get("matched_json", String.class), new TypeReference<List<String>>() {
                    });
                    TableSearchResult r = new TableSearchResult(row.get("layer_id", String.class), row.get("layer", String.class),
                            row.get("database_name", String.class), row.get("table_name", String.class), row.get("description", String.class),
                            fields == null ? List.of() : fields, row.get("quality_status", String.class));
                    r.setTableId(row.get("table_id", String.class));
                    r.setDatabaseId(row.get("database_id", String.class));
                    r.setQualifiedName(row.get("qualified_name", String.class));
                    r.setFormat(row.get("format", String.class));
                    r.setStatus(row.get("status", String.class));
                    String ownerId = row.get("owner_id", String.class);
                    if (ownerId != null) {
                        r.setOwner(new CatalogPrincipal(row.get("owner_type", String.class), ownerId));
                    }
                    r.setCertification(row.get("certification", String.class));
                    r.setTags(list(row.get("tags_json", String.class), new TypeReference<List<String>>() {
                    }));
                    r.setClassifications(list(row.get("classes_json", String.class), new TypeReference<List<String>>() {
                    }));
                    return r;
                })
                .all();
    }

    @Override
    public Mono<TableSearchFacets> facets(Tenant tenant, TableSearchQuery query) {
        if (query.readable().isEmpty()) {
            return Mono.just(TableSearchFacets.empty());
        }
        SearchSql sql = candidates(tenant, query);
        String select = sql.candidates()
                + "select 'layer' as facet, c.layer as value, count(*) as n from cand c group by c.layer "
                + "union all select 'format', lower(c.format), count(*) from cand c where c.format is not null group by lower(c.format) "
                + "union all select 'tag', g.tag, count(distinct c.table_id) from cand c join s_meta.table_tag g on g.table_id = c.table_id group by g.tag "
                + "union all select 'owner', c.owner_type || ':' || c.owner_id, count(*) from cand c where c.owner_id is not null "
                + "group by c.owner_type, c.owner_id "
                + "union all select 'certification', c.certification, count(*) from cand c group by c.certification "
                + "union all select 'quality', c.quality_status, count(*) from cand c where c.quality_status is not null group by c.quality_status "
                + "union all select 'classification', f.classification, count(distinct c.table_id) from cand c "
                + "join s_meta.field f on f.table_id = c.table_id where f.classification is not null and f.status = 'active' group by f.classification "
                + "union all select 'total', null, count(*) from cand c";
        return bind(this.databaseClient.sql(select), sql.parameters())
                .map((row, meta) -> new Object[]{row.get("facet", String.class), row.get("value", String.class), row.get("n", Long.class)})
                .all()
                .collectList()
                .map(rows -> {
                    long total = 0;
                    Map<String, List<TableSearchFacets.FacetCount>> facets = new LinkedHashMap<>();
                    TableSearchFacets.NAMES.forEach(n -> facets.put(n, new ArrayList<>()));
                    for (Object[] r : rows) {
                        long n = r[2] == null ? 0 : (Long) r[2];
                        if ("total".equals(r[0])) {
                            total = n;
                        } else if (facets.containsKey((String) r[0]) && r[1] != null) {
                            facets.get((String) r[0]).add(new TableSearchFacets.FacetCount((String) r[1], n));
                        }
                    }
                    facets.values().forEach(l -> l.sort(Comparator.comparingLong(TableSearchFacets.FacetCount::count).reversed()
                            .thenComparing(TableSearchFacets.FacetCount::value)));
                    return new TableSearchFacets(total, facets);
                });
    }

    @Override
    public Mono<Void> renameTechnical(Tenant tenant, Database database, Table table, String technicalName,
                                      String formerName, Instant renamedAt) {
        // In one statement: a display name chosen by a person, maybe at this very moment, is not overwritten.
        return this.databaseClient
                .sql("""
                        update s_meta."table" set
                        name = case when name = technical_name then :technical_name else name end,
                        technical_name = :technical_name,
                        engine_former_name = :former_name,
                        engine_renamed_at = :renamed_at
                        where tenant_id = :tenant_id and database_id = :database_id and id = :id
                        """)
                .bind("technical_name", technicalName)
                .bind("former_name", fromOrEmpty(formerName, String.class))
                .bind("renamed_at", fromOrEmpty(renamedAt, Instant.class))
                .bind("tenant_id", tenant.getId())
                .bind("database_id", database.getId())
                .bind("id", table.getId())
                .fetch().rowsUpdated()
                .then();
    }
}

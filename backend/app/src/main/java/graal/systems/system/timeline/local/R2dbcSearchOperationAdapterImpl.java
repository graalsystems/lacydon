package graal.systems.system.timeline.local;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.SearchDocument;
import graal.systems.system.SearchHit;
import graal.systems.security.rbac.GrantedResources;
import graal.systems.system.adapter.SearchOperationAdapter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Global search over the SOURCE TABLES, in PostgreSQL full text (ADR 0043, which meets the
 * return conditions of ADR 0026).
 *
 * <ul>
 *   <li><strong>No separate index.</strong> Each query reads {@code s_system.project}, {@code job},
 *       {@code workflow}, {@code infrastructure}, {@code endpoint} and {@code s_meta.layer},
 *       {@code database}, {@code table}, within the tenant. What no longer exists cannot be
 *       found, and there is nothing to reindex: the port's writes do nothing.</li>
 *   <li><strong>Relevance.</strong> {@code to_tsvector('simple', name || ' ' || description)} against a
 *       prefix {@code tsquery} ({@code word:*}, all required), ranked by {@code ts_rank}; plus an
 *       {@code ILIKE} on the name, for a substring in the middle of a word ({@code "ventes"} finds
 *       {@code "previsions-ventes-2026"}). {@code simple} dictionary: no stemming, technical
 *       names and both languages of the console are treated alike.</li>
 *   <li><strong>Permissions</strong>: the catalog branches take what the caller reads ({@code /catalog/read},
 *       ADR 0131) as parameters, so that the limit applies to readable objects: a layer or a database is found
 *       when it is granted or holds something granted, a table when it is granted itself or through its
 *       database or layer. For every other type the domain removes each result that the caller cannot read.</li>
 *   <li>Never {@code secret}, {@code identity}, {@code user}: no branch reads these tables.</li>
 * </ul>
 *
 * <p>Stored with the storage of the social part ({@code timeline.local}): like it, it reads {@code s_system}
 * AND {@code s_meta} read-only ({@code StorageSchemaIsolationTest} reserves each storage package proper
 * to its schema). Turned off with it ({@code graal.system.jdbc-timeline.enabled=false}): 501.</p>
 *
 * <p>The term NEVER goes into the SQL text: words are reduced to letters, digits and
 * {@code _} before forming the {@code tsquery}, bound as a parameter like the {@code ILIKE} pattern, whose
 * {@code %}, {@code _} and {@code \} are escaped.</p>
 */
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcSearchOperationAdapterImpl implements SearchOperationAdapter {

    /** At most this number of words in the {@code tsquery}: beyond that, the query gains nothing. */
    static final int MAX_TERMS = 8;

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}_]+");

    /** One branch per type: {@code type, id, name, description, project_id, layer_id, database_id, updated, document}. */
    private static final List<String> BRANCHES = List.of(
            branch(SearchHit.PROJECT, "s_system.project x", "null", "null", "null"),
            branch(SearchHit.JOB, "s_system.job x", "x.project_id", "null", "null"),
            branch(SearchHit.WORKFLOW, "s_system.workflow x", "x.project_id", "null", "null"),
            branch(SearchHit.INFRASTRUCTURE, "s_system.infrastructure x", "null", "null", "null"),
            branch(SearchHit.ENDPOINT, "s_system.endpoint x", "x.project_id", "null", "null"),
            branch(SearchHit.CATALOG, "s_meta.layer x", "null", "x.id", "null")
                    + " and (:all_catalog or x.id = any(:catalog) or exists (select 1 from s_meta.database d "
                    + "where d.tenant_id = x.tenant_id and d.layer_id = x.id and (d.id = any(:catalog) or exists "
                    + "(select 1 from s_meta.\"table\" t where t.tenant_id = d.tenant_id and t.database_id = d.id "
                    + "and t.id = any(:catalog)))))",
            branch(SearchHit.DATABASE, "s_meta.database x", "null", "x.layer_id", "x.id")
                    + " and (:all_catalog or x.id = any(:catalog) or x.layer_id = any(:catalog) or exists "
                    + "(select 1 from s_meta.\"table\" t where t.tenant_id = x.tenant_id and t.database_id = x.id "
                    + "and t.id = any(:catalog)))",
            // A table is read through its catalog: the layer comes from its database (join WITHIN the tenant).
            // 2026-10-19: its tags and glossary terms go into the document ("pii", "chiffre
            // d'affaires" find the table); a table gone from the engine (dropped) is no longer found.
            "select '" + SearchHit.TABLE + "' as type, x.id, x.name, x.description, null as project_id, d.layer_id, x.database_id, "
                    + "x.updated::timestamptz as updated, "
                    + "to_tsvector('simple', coalesce(x.name, '') || ' ' || coalesce(x.description, '') || ' ' "
                    + "|| coalesce((select string_agg(g.tag, ' ') from s_meta.table_tag g where g.table_id = x.id), '') || ' ' "
                    + "|| coalesce((select string_agg(gt.name, ' ') from s_meta.table_glossary_term tg join s_meta.glossary_term gt "
                    + "on gt.id = tg.term_id where tg.table_id = x.id), '')) as document "
                    + "from s_meta.\"table\" x join s_meta.database d on d.tenant_id = x.tenant_id and d.id = x.database_id "
                    + "where x.tenant_id = :tenant_id and x.status <> 'dropped' "
                    + "and (:all_catalog or x.id = any(:catalog) or x.database_id = any(:catalog) or d.layer_id = any(:catalog))");

    static final String SQL = "with q as (select to_tsquery('simple', :tsquery) as query) "
            + "select h.type, h.id, h.name, h.description, h.project_id, h.layer_id, h.database_id, h.updated, "
            + "ts_rank(h.document, q.query) as rank "
            + "from (" + String.join(" union all ", BRANCHES) + ") h, q "
            + "where (:tsquery <> '' and h.document @@ q.query) or h.name ilike :pattern escape '\\' "
            + "order by rank desc, h.updated desc nulls last, h.type, h.id "
            + "limit :limit";

    private final DatabaseClient databaseClient;

    private static String branch(String type, String table, String projectId, String layerId, String databaseId) {
        return "select '" + type + "' as type, x.id, x.name, x.description, " + projectId + " as project_id, "
                + layerId + " as layer_id, " + databaseId + " as database_id, x.updated::timestamptz as updated, "
                + "to_tsvector('simple', coalesce(x.name, '') || ' ' || coalesce(x.description, '')) as document "
                + "from " + table + " where x.tenant_id = :tenant_id";
    }

    /** {@code "Prévisions ventes"} → {@code "prévisions:* & ventes:*"}; nothing searchable → empty string. */
    static String tsquery(String query) {
        List<String> terms = new ArrayList<>();
        Matcher matcher = WORD.matcher(query == null ? "" : query);
        while (matcher.find() && terms.size() < MAX_TERMS) {
            terms.add(matcher.group().toLowerCase(Locale.ROOT) + ":*");
        }
        return String.join(" & ", terms);
    }

    /** The {@code ILIKE} pattern of a substring, metacharacters escaped. */
    static String pattern(String query) {
        String trimmed = query == null ? "" : query.trim();
        return "%" + trimmed.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }

    @Override
    public Flux<SearchHit> findByQuery(Tenant tenant, String query, int limit, GrantedResources catalogRead) {
        if (tenant == null || query == null || query.isBlank()) {
            return Flux.empty();
        }
        return this.databaseClient.sql(SQL)
                .bind("tenant_id", tenant.getId())
                .bind("tsquery", tsquery(query))
                .bind("pattern", pattern(query))
                .bind("limit", limit)
                .bind("all_catalog", catalogRead.all())
                .bind("catalog", catalogRead.ids().toArray(new String[0]))
                .map((row, meta) -> new SearchHit(
                        row.get("type", String.class),
                        row.get("id", String.class),
                        row.get("name", String.class),
                        row.get("description", String.class),
                        row.get("project_id", String.class),
                        row.get("layer_id", String.class),
                        row.get("database_id", String.class),
                        row.get("updated", Instant.class)))
                .all();
    }

    // --- the old index: nothing left to maintain (ADR 0043) -------------------------------------

    @Override
    public Mono<Void> indexAll(Tenant tenant) {
        return Mono.empty();
    }

    @Override
    public Mono<Void> delete(SearchDocument searchDocument) {
        return Mono.empty();
    }

    @Override
    public Mono<Void> save(SearchDocument searchDocument) {
        return Mono.empty();
    }

    @Override
    public Mono<Void> save(Tenant tenant, Object object) {
        return Mono.empty();
    }

    @Override
    public Mono<Void> update(SearchDocument searchDocument) {
        return Mono.empty();
    }

    @Override
    public Mono<Void> delete(Tenant tenant, Object object) {
        return Mono.empty();
    }

    @Override
    public Mono<Void> update(Tenant tenant, Object object) {
        return Mono.empty();
    }
}

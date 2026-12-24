package graal.systems.meta.jdbc;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.NothingWrittenException;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.CatalogPrincipal;
import graal.systems.core.json.JsonUtils;
import graal.systems.meta.GlossaryTerm;
import graal.systems.meta.GlossaryTermAsset;
import graal.systems.meta.StandardErrorCodes;
import graal.systems.meta.adapter.GlossaryRepositoryAdapter;
import io.r2dbc.spi.Row;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/** The business glossary ({@code s_meta.glossary_term}, 2026-10-19). Synonyms as JSON in a TEXT column. */
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcGlossaryRepositoryAdapterImpl implements GlossaryRepositoryAdapter {

    private final DatabaseClient databaseClient;
    private final ObjectMapper objectMapper;

    private GlossaryTerm map(Row row) {
        GlossaryTerm term = new GlossaryTerm();
        term.setId(row.get("id", String.class));
        term.setName(row.get("name", String.class));
        term.setDescription(row.get("description", String.class));
        String synonyms = row.get("synonyms", String.class);
        term.setSynonyms(synonyms == null || synonyms.isBlank() ? null : JsonUtils.parseJson(this.objectMapper, synonyms, new TypeReference<List<String>>() {
        }));
        String ownerId = row.get("owner_id", String.class);
        if (ownerId != null) {
            term.setOwner(new CatalogPrincipal(row.get("owner_type", String.class), ownerId));
        }
        term.setCreated(row.get("created", Instant.class));
        term.setUpdated(row.get("updated", Instant.class));
        return term;
    }

    private String synonyms(GlossaryTerm term) {
        return term.getSynonyms() == null || term.getSynonyms().isEmpty() ? null
                : JsonUtils.toJson(this.objectMapper, term.getSynonyms(), new TypeReference<List<String>>() {
                });
    }

    @Override
    public Flux<GlossaryTerm> findTerms(Tenant tenant, String search, int limit) {
        String pattern = search == null || search.isBlank() ? null
                : "%" + search.strip().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        String sql = "select * from s_meta.glossary_term where tenant_id = :tenant_id"
                + (pattern == null ? "" : " and (name ilike :pattern or coalesce(synonyms, '') ilike :pattern or coalesce(description, '') ilike :pattern)")
                + " order by lower(name), id limit :limit";
        DatabaseClient.GenericExecuteSpec spec = this.databaseClient.sql(sql).bind("tenant_id", tenant.getId()).bind("limit", limit);
        if (pattern != null) {
            spec = spec.bind("pattern", pattern);
        }
        return spec.map((row, meta) -> map(row)).all();
    }

    @Override
    public Mono<GlossaryTerm> findTermById(Tenant tenant, String id) {
        return this.databaseClient.sql("select * from s_meta.glossary_term where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId()).bind("id", id)
                .map((row, meta) -> map(row)).one();
    }

    @Override
    public Mono<GlossaryTerm> findTermByName(Tenant tenant, String name) {
        return this.databaseClient.sql("select * from s_meta.glossary_term where tenant_id = :tenant_id and lower(name) = lower(:name) limit 1")
                .bind("tenant_id", tenant.getId()).bind("name", name)
                .map((row, meta) -> map(row)).one();
    }

    @Override
    public Flux<GlossaryTerm> findTermsByIds(Tenant tenant, Collection<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return Flux.empty();
        }
        return this.databaseClient.sql("select * from s_meta.glossary_term where tenant_id = :tenant_id and id = any(:ids)")
                .bind("tenant_id", tenant.getId()).bind("ids", ids.toArray(new String[0]))
                .map((row, meta) -> map(row)).all();
    }

    @Override
    public Mono<GlossaryTerm> createTerm(Tenant tenant, GlossaryTerm term) {
        return this.databaseClient.sql("""
                        insert into s_meta.glossary_term(id, tenant_id, name, description, synonyms, owner_type, owner_id, created, updated)
                        values (:id, :tenant_id, :name, :description, :synonyms, :owner_type, :owner_id, :created, :updated)""")
                .bind("id", term.getId())
                .bind("tenant_id", tenant.getId())
                .bind("name", term.getName())
                .bind("description", fromOrEmpty(term.getDescription(), String.class))
                .bind("synonyms", fromOrEmpty(synonyms(term), String.class))
                .bind("owner_type", fromOrEmpty(term.getOwner() == null ? null : term.getOwner().type(), String.class))
                .bind("owner_id", fromOrEmpty(term.getOwner() == null ? null : term.getOwner().id(), String.class))
                .bind("created", term.getCreated())
                .bind("updated", term.getUpdated())
                .then()
                .thenReturn(term);
    }

    @Override
    public Mono<GlossaryTerm> updateTerm(Tenant tenant, GlossaryTerm term) {
        return this.databaseClient.sql("""
                        update s_meta.glossary_term set name = :name, description = :description, synonyms = :synonyms,
                        owner_type = :owner_type, owner_id = :owner_id, updated = :updated
                        where tenant_id = :tenant_id and id = :id""")
                .bind("name", term.getName())
                .bind("description", fromOrEmpty(term.getDescription(), String.class))
                .bind("synonyms", fromOrEmpty(synonyms(term), String.class))
                .bind("owner_type", fromOrEmpty(term.getOwner() == null ? null : term.getOwner().type(), String.class))
                .bind("owner_id", fromOrEmpty(term.getOwner() == null ? null : term.getOwner().id(), String.class))
                .bind("updated", term.getUpdated())
                .bind("tenant_id", tenant.getId())
                .bind("id", term.getId())
                .fetch().rowsUpdated()
                .flatMap(NothingWrittenException.atLeastOne(term, () -> StandardErrorCodes.GLOSSARY_TERM_NOT_FOUND.getError()));
    }

    @Override
    public Mono<Void> deleteTerm(Tenant tenant, String id) {
        return this.databaseClient.sql("delete from s_meta.glossary_term where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId()).bind("id", id)
                .fetch().rowsUpdated()
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.GLOSSARY_TERM_NOT_FOUND.getError()));
    }

    @Override
    public Flux<GlossaryTermAsset> findAssets(Tenant tenant, String termId) {
        return this.databaseClient.sql("""
                        select 'table' as kind, l.id as layer_id, l.technical_name as layer, d.technical_name as database_name,
                               t.technical_name as table_name, null as field_name, t.qualified_name,
                               d.id as database_id, t.id as table_id
                        from s_meta.table_glossary_term x
                        join s_meta."table" t on t.id = x.table_id
                        join s_meta.database d on d.id = t.database_id
                        join s_meta.layer l on l.id = d.layer_id
                        where x.tenant_id = :tenant_id and t.tenant_id = :tenant_id and x.term_id = :term_id
                        union all
                        select 'field', l.id, l.technical_name, d.technical_name, t.technical_name, f.technical_name, t.qualified_name, d.id, t.id
                        from s_meta.field_glossary_term x
                        join s_meta.field f on f.id = x.field_id
                        join s_meta."table" t on t.id = f.table_id
                        join s_meta.database d on d.id = t.database_id
                        join s_meta.layer l on l.id = d.layer_id
                        where x.tenant_id = :tenant_id and f.tenant_id = :tenant_id and x.term_id = :term_id
                        order by 3, 4, 5, 6 nulls first
                        limit 1000""")
                .bind("tenant_id", tenant.getId()).bind("term_id", termId)
                .map((row, meta) -> new GlossaryTermAsset(row.get("kind", String.class), row.get("layer_id", String.class),
                        row.get("layer", String.class), row.get("database_name", String.class), row.get("table_name", String.class),
                        row.get("field_name", String.class), row.get("qualified_name", String.class),
                        row.get("database_id", String.class), row.get("table_id", String.class)))
                .all();
    }
}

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
 * La recherche globale sur les TABLES SOURCES, en PostgreSQL plein texte (ADR 0043, qui remplit les
 * conditions de retour de l'ADR 0026).
 *
 * <ul>
 *   <li><strong>Pas d'index séparé.</strong> Chaque requête lit {@code s_system.project}, {@code job},
 *       {@code workflow}, {@code infrastructure}, {@code endpoint} et {@code s_meta.layer},
 *       {@code database}, {@code table}, dans le locataire. Ce qui n'existe plus ne peut pas être
 *       trouvé, et il n'y a rien à réindexer : les écritures du port ne font rien.</li>
 *   <li><strong>Pertinence.</strong> {@code to_tsvector('simple', nom || ' ' || description)} contre un
 *       {@code tsquery} de préfixes ({@code mot:*}, tous exigés), classé par {@code ts_rank} ; plus un
 *       {@code ILIKE} sur le nom, pour une sous-chaîne au milieu d'un mot ({@code "ventes"} trouve
 *       {@code "previsions-ventes-2026"}). Dictionnaire {@code simple} : pas de racinisation, les
 *       noms techniques et les deux langues de la console sont traités pareil.</li>
 *   <li><strong>Jamais de droit ici</strong> : le domaine retire chaque résultat que l'appelant ne
 *       peut pas lire. Ce dépôt ne connaît que le locataire, lié en paramètre à chaque branche.</li>
 *   <li>Jamais {@code secret}, {@code identity}, {@code user} : aucune branche ne lit ces tables.</li>
 * </ul>
 *
 * <p>Rangé avec le stockage du volet social ({@code timeline.local}) : comme lui, il lit {@code s_system}
 * ET {@code s_meta} en lecture seule ({@code StorageSchemaIsolationTest} réserve chaque paquet de stockage
 * proprement dit à son schéma). Coupé avec lui ({@code graal.system.jdbc-timeline.enabled=false}) : 501.</p>
 *
 * <p>Le terme n'entre JAMAIS dans le texte SQL : les mots sont réduits à des lettres, chiffres et
 * {@code _} avant de former le {@code tsquery}, lié en paramètre comme le motif {@code ILIKE}, dont
 * {@code %}, {@code _} et {@code \} sont échappés.</p>
 */
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcSearchOperationAdapterImpl implements SearchOperationAdapter {

    /** Au plus ce nombre de mots dans le {@code tsquery} : au-delà, la requête ne gagne rien. */
    static final int MAX_TERMS = 8;

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}_]+");

    /** Une branche par type : {@code type, id, name, description, project_id, layer_id, database_id, updated, document}. */
    private static final List<String> BRANCHES = List.of(
            branch(SearchHit.PROJECT, "s_system.project x", "null", "null", "null"),
            branch(SearchHit.JOB, "s_system.job x", "x.project_id", "null", "null"),
            branch(SearchHit.WORKFLOW, "s_system.workflow x", "x.project_id", "null", "null"),
            branch(SearchHit.INFRASTRUCTURE, "s_system.infrastructure x", "null", "null", "null"),
            branch(SearchHit.ENDPOINT, "s_system.endpoint x", "x.project_id", "null", "null"),
            branch(SearchHit.CATALOG, "s_meta.layer x", "null", "x.id", "null"),
            branch(SearchHit.DATABASE, "s_meta.database x", "null", "x.layer_id", "x.id"),
            // Une table se lit par son catalogue : la couche vient de sa base (jointure DANS le locataire).
            // 2026-10-19 : ses tags et ses termes de glossaire entrent dans le document (« pii », « chiffre
            // d'affaires » trouvent la table) ; une table disparue du moteur (dropped) n'est plus trouvée.
            "select '" + SearchHit.TABLE + "' as type, x.id, x.name, x.description, null as project_id, d.layer_id, x.database_id, "
                    + "x.updated::timestamptz as updated, "
                    + "to_tsvector('simple', coalesce(x.name, '') || ' ' || coalesce(x.description, '') || ' ' "
                    + "|| coalesce((select string_agg(g.tag, ' ') from s_meta.table_tag g where g.table_id = x.id), '') || ' ' "
                    + "|| coalesce((select string_agg(gt.name, ' ') from s_meta.table_glossary_term tg join s_meta.glossary_term gt "
                    + "on gt.id = tg.term_id where tg.table_id = x.id), '')) as document "
                    + "from s_meta.\"table\" x join s_meta.database d on d.tenant_id = x.tenant_id and d.id = x.database_id "
                    + "where x.tenant_id = :tenant_id and x.status <> 'dropped'");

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

    /** {@code "Prévisions ventes"} → {@code "prévisions:* & ventes:*"} ; rien de cherchable → chaîne vide. */
    static String tsquery(String query) {
        List<String> terms = new ArrayList<>();
        Matcher matcher = WORD.matcher(query == null ? "" : query);
        while (matcher.find() && terms.size() < MAX_TERMS) {
            terms.add(matcher.group().toLowerCase(Locale.ROOT) + ":*");
        }
        return String.join(" & ", terms);
    }

    /** Le motif {@code ILIKE} d'une sous-chaîne, métacaractères échappés. */
    static String pattern(String query) {
        String trimmed = query == null ? "" : query.trim();
        return "%" + trimmed.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }

    @Override
    public Flux<SearchHit> findByQuery(Tenant tenant, String query, int limit) {
        if (tenant == null || query == null || query.isBlank()) {
            return Flux.empty();
        }
        return this.databaseClient.sql(SQL)
                .bind("tenant_id", tenant.getId())
                .bind("tsquery", tsquery(query))
                .bind("pattern", pattern(query))
                .bind("limit", limit)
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

    // --- l'ancien index : plus rien à tenir (ADR 0043) ------------------------------------------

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

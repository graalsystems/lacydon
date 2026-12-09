package graal.systems.ai.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AiException;
import graal.systems.ai.RagChunk;
import graal.systems.ai.RagDocument;
import graal.systems.ai.RagHit;
import graal.systems.ai.RagIndex;
import graal.systems.ai.adapter.RagRepositoryAdapter;
import io.r2dbc.spi.Row;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static graal.systems.ai.jdbc.R2dbcLlmRepositoryAdapterImpl.instant;
import static graal.systems.ai.jdbc.R2dbcLlmRepositoryAdapterImpl.utc;
import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/**
 * Le stockage du RAG (F7.7), schéma {@code s_ai} ({@code db.changelog-ai-updates-0.1-rag.xml}).
 *
 * <h2>Deux moteurs de recherche, un seul stockage</h2>
 * <p>Les vecteurs sont en {@code real[]}. Si l'extension {@code vector} (pgvector) est installée — ou
 * si graal-api peut l'installer —, chaque index RAG reçoit, quand sa dimension est connue, un index
 * HNSW PARTIEL sur l'expression {@code (embedding::vector(D))}, et la recherche passe par l'opérateur
 * de distance cosinus {@code <=>}. Sinon (PostgreSQL sans pgvector, comme celui de la boucle locale),
 * la similarité cosinus est calculée en SQL sur les tableaux : la fonction est la même, plus lente sur
 * un gros corpus. L'identifiant de l'index et la dimension sont écrits dans le SQL (l'index partiel
 * n'est retenu par le planificateur que sur une constante) : l'identifiant est un UUID vérifié, la
 * dimension un entier.</p>
 */
@Slf4j
@Service
public class R2dbcRagRepositoryAdapterImpl implements RagRepositoryAdapter {

    static final Pattern UUID_TEXT = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    static final int HNSW_MAX_DIMENSION = 2000;

    private final DatabaseClient db;
    private final TransactionalOperator tx;
    private final JsonMapper json;
    private final Mono<String> backend;

    public R2dbcRagRepositoryAdapterImpl(DatabaseClient db, ReactiveTransactionManager transactionManager, JsonMapper json) {
        this.db = db;
        this.tx = TransactionalOperator.create(transactionManager);
        this.json = json;
        this.backend = detectBackend().cache();
    }

    private Mono<String> detectBackend() {
        return Mono.defer(() -> this.db.sql("select count(*) as n from pg_extension where extname = 'vector'")
                        .map((row, meta) -> row.get("n", Long.class)).one())
                .flatMap(n -> n > 0 ? Mono.just("pgvector") : this.db.sql("create extension if not exists vector")
                        .then()
                        .thenReturn("pgvector")
                        .onErrorResume(e -> {
                            log.info("RAG : extension vector indisponible ({}), recherche portable", e.getMessage());
                            return Mono.just("portable");
                        }))
                .onErrorResume(e -> Mono.just("portable"))
                .doOnNext(b -> log.info("RAG : moteur de recherche {}", b));
    }

    @Override
    public Mono<String> vectorBackend() {
        return this.backend;
    }

    // --- index -----------------------------------------------------------------------------------

    private static final String INDEX_SELECT = """
            select i.*, (select count(*) from s_ai.rag_document d where d.tenant_id = i.tenant_id and d.index_id = i.id) as documents,
                   (select count(*) from s_ai.rag_chunk c where c.tenant_id = i.tenant_id and c.index_id = i.id) as chunks
            from s_ai.rag_index i""";

    private static RagIndex index(Row row) {
        Long documents = row.get("documents", Long.class);
        Long chunks = row.get("chunks", Long.class);
        return new RagIndex(row.get("id", String.class), row.get("tenant_id", String.class), row.get("project_id", String.class),
                row.get("name", String.class), row.get("description", String.class), row.get("embedding_model", String.class),
                row.get("dimension", Integer.class), row.get("chunk_size", Integer.class), row.get("chunk_overlap", Integer.class),
                row.get("backend", String.class), documents == null ? 0 : documents, chunks == null ? 0 : chunks,
                instant(row, "created"), instant(row, "updated"));
    }

    @Override
    public Flux<RagIndex> findIndexes(String tenantId, String projectId) {
        if (projectId == null) {
            return this.db.sql(INDEX_SELECT + " where i.tenant_id = :tenant_id order by i.name").bind("tenant_id", tenantId)
                    .map((row, meta) -> index(row)).all();
        }
        return this.db.sql(INDEX_SELECT + " where i.tenant_id = :tenant_id and i.project_id = :project_id order by i.name")
                .bind("tenant_id", tenantId).bind("project_id", projectId)
                .map((row, meta) -> index(row)).all();
    }

    @Override
    public Mono<RagIndex> findIndex(String tenantId, String id) {
        return this.db.sql(INDEX_SELECT + " where i.tenant_id = :tenant_id and i.id = :id").bind("tenant_id", tenantId).bind("id", id)
                .map((row, meta) -> index(row)).one();
    }

    @Override
    public Mono<RagIndex> createIndex(RagIndex i) {
        return this.db.sql("""
                        insert into s_ai.rag_index(id, tenant_id, project_id, name, description, embedding_model, dimension, chunk_size,
                            chunk_overlap, backend, created, updated)
                        values (:id, :tenant_id, :project_id, :name, :description, :embedding_model, null, :chunk_size, :chunk_overlap,
                            null, :created, :updated)""")
                .bind("id", i.id()).bind("tenant_id", i.tenantId()).bind("project_id", i.projectId()).bind("name", i.name())
                .bind("description", fromOrEmpty(i.description(), String.class)).bind("embedding_model", i.embeddingModel())
                .bind("chunk_size", i.chunkSize()).bind("chunk_overlap", i.chunkOverlap())
                .bind("created", utc(i.created())).bind("updated", utc(i.updated()))
                .fetch().rowsUpdated()
                .thenReturn(i)
                .onErrorResume(DataIntegrityViolationException.class,
                        e -> Mono.error(AiException.conflict("ALREADY_EXISTS", "An index already has this name in the project")));
    }

    @Override
    public Mono<RagIndex> fixDimension(RagIndex index, int dimension) {
        return this.backend.flatMap(backend -> this.db.sql("""
                                update s_ai.rag_index set dimension = :dimension, backend = :backend, updated = :updated
                                where tenant_id = :tenant_id and id = :id and dimension is null""")
                        .bind("dimension", dimension).bind("backend", backend).bind("updated", utc(Instant.now()))
                        .bind("tenant_id", index.tenantId()).bind("id", index.id())
                        .fetch().rowsUpdated()
                        .flatMap(n -> n > 0 && "pgvector".equals(backend) ? createHnsw(index.id(), dimension) : Mono.empty())
                        .then(findIndex(index.tenantId(), index.id())))
                .switchIfEmpty(Mono.error(() -> AiException.notFound("RAG_INDEX_NOT_FOUND", "Index " + index.id() + " does not exist")));
    }

    /**
     * L'identifiant d'un index RAG en littéral SQL : SEULEMENT un UUID (vérifié par {@link #UUID_TEXT}, que
     * le serveur tire lui-même), parce que l'index HNSW partiel n'est retenu par le planificateur que sur
     * une constante. Toute autre valeur lève : elle ne peut pas atteindre le SQL.
     */
    static String uuidLiteral(String id) {
        if (id == null || !UUID_TEXT.matcher(id).matches()) {
            throw new IllegalArgumentException("identifiant d'index RAG invalide");
        }
        return "'" + id + "'";
    }

    static String hnswName(String indexId) {
        return "ix_rag_hnsw_" + indexId.replace("-", "");
    }

    private Mono<Void> createHnsw(String indexId, int dimension) {
        if (!UUID_TEXT.matcher(indexId).matches() || dimension < 1 || dimension > HNSW_MAX_DIMENSION) {
            return Mono.empty();
        }
        return this.db.sql("create index if not exists " + hnswName(indexId) + " on s_ai.rag_chunk using hnsw ((embedding::vector("
                        + dimension + ")) vector_cosine_ops) where index_id = " + uuidLiteral(indexId))
                .then()
                .onErrorResume(e -> {
                    log.warn("RAG : index HNSW non créé pour {} ({}), la recherche reste exacte", indexId, e.getMessage());
                    return Mono.empty();
                });
    }

    @Override
    public Mono<Boolean> deleteIndex(String tenantId, String id) {
        Mono<Long> work = this.db.sql("delete from s_ai.rag_chunk where tenant_id = :tenant_id and index_id = :id")
                .bind("tenant_id", tenantId).bind("id", id).fetch().rowsUpdated()
                .then(this.db.sql("delete from s_ai.rag_document where tenant_id = :tenant_id and index_id = :id")
                        .bind("tenant_id", tenantId).bind("id", id).fetch().rowsUpdated())
                .then(this.db.sql("delete from s_ai.rag_index where tenant_id = :tenant_id and id = :id")
                        .bind("tenant_id", tenantId).bind("id", id).fetch().rowsUpdated());
        Mono<Void> dropHnsw = UUID_TEXT.matcher(id).matches()
                ? this.db.sql("drop index if exists s_ai." + hnswName(id)).then().onErrorResume(e -> Mono.empty())
                : Mono.empty();
        return this.tx.transactional(work).flatMap(n -> n > 0 ? dropHnsw.thenReturn(true) : Mono.just(false));
    }

    // --- documents -------------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private RagDocument document(Row row) {
        String metadata = row.get("metadata", String.class);
        Map<String, Object> map = metadata == null || metadata.isBlank() ? Map.of() : this.json.readValue(metadata, LinkedHashMap.class);
        return new RagDocument(row.get("id", String.class), row.get("tenant_id", String.class), row.get("index_id", String.class),
                row.get("title", String.class), row.get("source", String.class), row.get("mime_type", String.class),
                row.get("size_bytes", Long.class), row.get("chunk_count", Integer.class), map, instant(row, "created"));
    }

    @Override
    public Flux<RagDocument> findDocuments(String tenantId, String indexId) {
        return this.db.sql("select * from s_ai.rag_document where tenant_id = :tenant_id and index_id = :index_id order by created desc, id")
                .bind("tenant_id", tenantId).bind("index_id", indexId)
                .map((row, meta) -> document(row)).all();
    }

    static Float[] boxed(float[] vector) {
        Float[] out = new Float[vector.length];
        for (int i = 0; i < vector.length; i++) {
            out[i] = vector[i];
        }
        return out;
    }

    @Override
    public Mono<RagDocument> saveDocument(RagDocument d, List<RagChunk> chunks) {
        Mono<Long> document = this.db.sql("""
                        insert into s_ai.rag_document(id, tenant_id, index_id, title, source, mime_type, size_bytes, chunk_count, metadata, created)
                        values (:id, :tenant_id, :index_id, :title, :source, :mime_type, :size_bytes, :chunk_count, :metadata, :created)""")
                .bind("id", d.id()).bind("tenant_id", d.tenantId()).bind("index_id", d.indexId()).bind("title", d.title())
                .bind("source", fromOrEmpty(d.source(), String.class)).bind("mime_type", fromOrEmpty(d.mimeType(), String.class))
                .bind("size_bytes", d.sizeBytes()).bind("chunk_count", d.chunkCount())
                .bind("metadata", this.json.writeValueAsString(d.metadata() == null ? Map.of() : d.metadata()))
                .bind("created", utc(d.created()))
                .fetch().rowsUpdated();
        Flux<Long> rows = Flux.fromIterable(chunks).concatMap(c -> this.db.sql("""
                        insert into s_ai.rag_chunk(id, tenant_id, index_id, document_id, ordinal, content, embedding)
                        values (:id, :tenant_id, :index_id, :document_id, :ordinal, :content, :embedding)""")
                .bind("id", c.id()).bind("tenant_id", c.tenantId()).bind("index_id", c.indexId()).bind("document_id", c.documentId())
                .bind("ordinal", c.ordinal()).bind("content", c.content()).bind("embedding", boxed(c.embedding()))
                .fetch().rowsUpdated());
        return this.tx.transactional(document.thenMany(rows).then()).thenReturn(d);
    }

    @Override
    public Mono<Boolean> deleteDocument(String tenantId, String indexId, String documentId) {
        Mono<Long> work = this.db.sql("delete from s_ai.rag_chunk where tenant_id = :tenant_id and index_id = :index_id and document_id = :id")
                .bind("tenant_id", tenantId).bind("index_id", indexId).bind("id", documentId).fetch().rowsUpdated()
                .then(this.db.sql("delete from s_ai.rag_document where tenant_id = :tenant_id and index_id = :index_id and id = :id")
                        .bind("tenant_id", tenantId).bind("index_id", indexId).bind("id", documentId).fetch().rowsUpdated());
        return this.tx.transactional(work).map(n -> n > 0);
    }

    // --- recherche -------------------------------------------------------------------------------

    private static RagHit hit(Row row) {
        Double score = row.get("score", Double.class);
        return new RagHit(row.get("id", String.class), row.get("document_id", String.class), row.get("title", String.class),
                row.get("source", String.class), row.get("ordinal", Integer.class), row.get("content", String.class),
                score == null ? 0 : score);
    }

    static String literal(float[] vector) {
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append(Float.isFinite(vector[i]) ? vector[i] : 0f);
        }
        return out.append(']').toString();
    }

    @Override
    public Flux<RagHit> search(RagIndex index, float[] vector, int topK) {
        if (index.dimension() == null || vector.length != index.dimension()) {
            return Flux.error(AiException.badRequest("RAG_DIMENSION_MISMATCH", "The query vector does not match the index dimension"));
        }
        int k = Math.max(1, Math.min(topK, 50));
        if ("pgvector".equals(index.backend()) && UUID_TEXT.matcher(index.id()).matches()) {
            int d = index.dimension();
            String distance = "(c.embedding::vector(" + d + ")) <=> cast(:q as vector(" + d + "))";
            return this.db.sql("select c.id, c.document_id, c.ordinal, c.content, doc.title, doc.source, 1 - (" + distance + ") as score "
                            + "from s_ai.rag_chunk c join s_ai.rag_document doc on doc.id = c.document_id "
                            + "where c.tenant_id = :tenant_id and c.index_id = " + uuidLiteral(index.id()) + " "
                            + "order by " + distance + " limit :k")
                    .bind("tenant_id", index.tenantId()).bind("q", literal(vector)).bind("k", k)
                    .map((row, meta) -> hit(row)).all();
        }
        double norm = 0;
        for (float v : vector) {
            norm += (double) v * v;
        }
        norm = Math.sqrt(norm);
        return this.db.sql("""
                        select c.id, c.document_id, c.ordinal, c.content, doc.title, doc.source,
                               (select sum(a * b) from unnest(c.embedding, cast(:q as real[])) as t(a, b))
                               / nullif(sqrt((select sum(a * a) from unnest(c.embedding) as t(a))) * :norm, 0) as score
                        from s_ai.rag_chunk c join s_ai.rag_document doc on doc.id = c.document_id
                        where c.tenant_id = :tenant_id and c.index_id = :index_id
                        order by score desc nulls last limit :k""")
                .bind("tenant_id", index.tenantId()).bind("index_id", index.id()).bind("q", boxed(vector))
                .bind("norm", norm).bind("k", k)
                .map((row, meta) -> hit(row)).all();
    }

    @Override
    public Mono<Boolean> projectExists(String tenantId, String projectId) {
        return this.db.sql("select count(*) as n from s_system.project where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenantId).bind("id", projectId)
                .map((row, meta) -> row.get("n", Long.class)).one()
                .map(n -> n > 0).defaultIfEmpty(false);
    }
}

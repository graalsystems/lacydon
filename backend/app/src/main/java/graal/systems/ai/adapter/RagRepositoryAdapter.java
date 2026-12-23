package graal.systems.ai.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.RagChunk;
import graal.systems.ai.RagDocument;
import graal.systems.ai.RagHit;
import graal.systems.ai.RagIndex;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

/** The RAG storage (schema {@code s_ai}): indexes, documents, chunks and their vectors. */
public interface RagRepositoryAdapter {

    /** @param projectId {@code null} = all the tenant's indexes */
    Flux<RagIndex> findIndexes(String tenantId, String projectId);

    Mono<RagIndex> findIndex(String tenantId, String id);

    Mono<RagIndex> createIndex(RagIndex index);

    /** Fixes the dimension (and the search engine) at the first document; creates the HNSW index if pgvector is there. */
    Mono<RagIndex> fixDimension(RagIndex index, int dimension);

    /** Deletes the index, its documents, its chunks; true if the index existed. */
    Mono<Boolean> deleteIndex(String tenantId, String id);

    Flux<RagDocument> findDocuments(String tenantId, String indexId);

    Mono<RagDocument> saveDocument(RagDocument document, List<RagChunk> chunks);

    Mono<Boolean> deleteDocument(String tenantId, String indexId, String documentId);

    /** The {@code topK} chunks closest to {@code vector}, from best to worst. */
    Flux<RagHit> search(RagIndex index, float[] vector, int topK);

    /** {@code pgvector} if the {@code vector} extension is (or could be) installed, otherwise {@code portable}. */
    Mono<String> vectorBackend();

    Mono<Boolean> projectExists(String tenantId, String projectId);
}

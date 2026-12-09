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

/** Le stockage du RAG (schéma {@code s_ai}) : index, documents, morceaux et leurs vecteurs. */
public interface RagRepositoryAdapter {

    /** @param projectId {@code null} = tous les index du locataire */
    Flux<RagIndex> findIndexes(String tenantId, String projectId);

    Mono<RagIndex> findIndex(String tenantId, String id);

    Mono<RagIndex> createIndex(RagIndex index);

    /** Fixe la dimension (et le moteur de recherche) au premier document ; crée l'index HNSW si pgvector est là. */
    Mono<RagIndex> fixDimension(RagIndex index, int dimension);

    /** Supprime l'index, ses documents, ses morceaux ; vrai si l'index existait. */
    Mono<Boolean> deleteIndex(String tenantId, String id);

    Flux<RagDocument> findDocuments(String tenantId, String indexId);

    Mono<RagDocument> saveDocument(RagDocument document, List<RagChunk> chunks);

    Mono<Boolean> deleteDocument(String tenantId, String indexId, String documentId);

    /** Les {@code topK} morceaux les plus proches de {@code vector}, du meilleur au moins bon. */
    Flux<RagHit> search(RagIndex index, float[] vector, int topK);

    /** {@code pgvector} si l'extension {@code vector} est (ou a pu être) installée, sinon {@code portable}. */
    Mono<String> vectorBackend();

    Mono<Boolean> projectExists(String tenantId, String projectId);
}

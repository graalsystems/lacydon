package graal.systems.ai;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;

/**
 * A RAG index of a project (F7.7): its documents, split into chunks, and their vectors computed by
 * the gateway with {@link #embeddingModel()}. {@link #dimension()} is known from the first document.
 *
 * @param backend {@code pgvector} (extension present, partial HNSW index) or {@code portable}
 *                (cosine computed in SQL on {@code real[]})
 */
public record RagIndex(String id, String tenantId, String projectId, String name, String description,
                       String embeddingModel, Integer dimension, int chunkSize, int chunkOverlap, String backend,
                       long documentCount, long chunkCount, Instant created, Instant updated) {

    public RagIndex withDimension(int dimension, String backend) {
        return new RagIndex(this.id, this.tenantId, this.projectId, this.name, this.description, this.embeddingModel,
                dimension, this.chunkSize, this.chunkOverlap, backend, this.documentCount, this.chunkCount, this.created, this.updated);
    }
}

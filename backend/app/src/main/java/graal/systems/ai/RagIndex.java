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
 * Un index RAG d'un projet (F7.7) : ses documents, découpés en morceaux, et leurs vecteurs calculés par
 * la passerelle avec {@link #embeddingModel()}. {@link #dimension()} est connue au premier document.
 *
 * @param backend {@code pgvector} (extension présente, index HNSW partiel) ou {@code portable}
 *                (cosinus calculé en SQL sur {@code real[]})
 */
public record RagIndex(String id, String tenantId, String projectId, String name, String description,
                       String embeddingModel, Integer dimension, int chunkSize, int chunkOverlap, String backend,
                       long documentCount, long chunkCount, Instant created, Instant updated) {

    public RagIndex withDimension(int dimension, String backend) {
        return new RagIndex(this.id, this.tenantId, this.projectId, this.name, this.description, this.embeddingModel,
                dimension, this.chunkSize, this.chunkOverlap, backend, this.documentCount, this.chunkCount, this.created, this.updated);
    }
}

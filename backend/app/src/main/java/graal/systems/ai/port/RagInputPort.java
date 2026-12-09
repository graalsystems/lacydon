package graal.systems.ai.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.RagAnswer;
import graal.systems.ai.RagDocument;
import graal.systems.ai.RagHit;
import graal.systems.ai.RagIndex;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Map;

/** Le RAG d'un projet (F7.7) : index, ingestion (texte, fichier, table), recherche, réponse sourcée. */
public interface RagInputPort {

    Flux<RagIndex> findIndexes(Tenant tenant, String projectId);

    Mono<RagIndex> findIndex(Tenant tenant, String indexId);

    Mono<RagIndex> createIndex(Tenant tenant, Map<String, Object> body);

    Mono<Void> deleteIndex(Tenant tenant, String indexId);

    Flux<RagDocument> findDocuments(Tenant tenant, String indexId);

    Mono<RagDocument> addText(Tenant tenant, String indexId, Map<String, Object> body);

    Mono<RagDocument> addFile(Tenant tenant, String indexId, String filename, String mimeType, byte[] content);

    Mono<RagDocument> addTable(Tenant tenant, String indexId, Map<String, Object> body);

    Mono<Void> deleteDocument(Tenant tenant, String indexId, String documentId);

    Flux<RagHit> search(Tenant tenant, String indexId, Map<String, Object> body);

    Mono<RagAnswer> ask(Tenant tenant, String indexId, Map<String, Object> body);
}

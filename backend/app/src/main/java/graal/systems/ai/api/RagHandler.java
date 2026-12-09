package graal.systems.ai.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AiException;
import graal.systems.ai.RagAnswer;
import graal.systems.ai.RagDocument;
import graal.systems.ai.RagHit;
import graal.systems.ai.RagIndex;
import graal.systems.ai.domain.DocumentText;
import graal.systems.ai.port.RagInputPort;
import graal.systems.core.Tenant;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static graal.systems.ai.api.AiResponses.iso;
import static graal.systems.ai.api.LlmOpenAiHandler.body;

/** Les routes du RAG (F7.7) : {@code /rag/indexes…}. */
@Component
public class RagHandler {

    private final RagInputPort rag;
    private final AiTenantResolver tenants;

    public RagHandler(RagInputPort rag, AiTenantResolver tenants) {
        this.rag = rag;
        this.tenants = tenants;
    }

    private Mono<ServerResponse> withTenant(ServerRequest request, Function<Tenant, Mono<ServerResponse>> work) {
        return this.tenants.tenant(request).flatMap(work).onErrorResume(AiException.class, AiResponses::graalError);
    }

    static Map<String, Object> index(RagIndex i) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", i.id());
        out.put("project_id", i.projectId());
        out.put("name", i.name());
        out.put("description", i.description());
        out.put("embedding_model", i.embeddingModel());
        out.put("dimension", i.dimension());
        out.put("chunk_size", i.chunkSize());
        out.put("chunk_overlap", i.chunkOverlap());
        out.put("backend", i.backend());
        out.put("document_count", i.documentCount());
        out.put("chunk_count", i.chunkCount());
        out.put("created", iso(i.created()));
        out.put("updated", iso(i.updated()));
        return out;
    }

    static Map<String, Object> document(RagDocument d) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", d.id());
        out.put("index_id", d.indexId());
        out.put("title", d.title());
        out.put("source", d.source());
        out.put("mime_type", d.mimeType());
        out.put("size_bytes", d.sizeBytes());
        out.put("chunk_count", d.chunkCount());
        out.put("metadata", d.metadata());
        out.put("created", iso(d.created()));
        return out;
    }

    static Map<String, Object> hit(RagHit h, Integer number) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (number != null) {
            out.put("n", number);
        }
        out.put("chunk_id", h.chunkId());
        out.put("document_id", h.documentId());
        out.put("title", h.title());
        out.put("source", h.source());
        out.put("ordinal", h.ordinal());
        out.put("content", h.content());
        out.put("score", Math.round(h.score() * 10_000d) / 10_000d);
        return out;
    }

    static Map<String, Object> answer(RagAnswer a) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("answer", a.answer());
        out.put("model", a.model());
        List<Map<String, Object>> sources = new ArrayList<>();
        for (int i = 0; i < a.sources().size(); i++) {
            sources.add(hit(a.sources().get(i), i + 1));
        }
        out.put("sources", sources);
        out.put("cited", a.cited());
        out.put("usage", Map.of("prompt_tokens", a.promptTokens(), "completion_tokens", a.completionTokens(),
                "total_tokens", a.promptTokens() + a.completionTokens()));
        return out;
    }

    public Mono<ServerResponse> findIndexes(ServerRequest request) {
        return withTenant(request, t -> this.rag.findIndexes(t, request.queryParam("project_id").orElse(null))
                .map(RagHandler::index).collectList().flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> createIndex(ServerRequest request) {
        return withTenant(request, t -> body(request).flatMap(b -> this.rag.createIndex(t, b))
                .flatMap(i -> AiResponses.created("/api/v1/rag/indexes/" + i.id(), index(i))));
    }

    public Mono<ServerResponse> findIndex(ServerRequest request) {
        return withTenant(request, t -> this.rag.findIndex(t, request.pathVariable("indexId")).map(RagHandler::index).flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> deleteIndex(ServerRequest request) {
        return withTenant(request, t -> this.rag.deleteIndex(t, request.pathVariable("indexId")).then(AiResponses.noContent()));
    }

    public Mono<ServerResponse> findDocuments(ServerRequest request) {
        return withTenant(request, t -> this.rag.findDocuments(t, request.pathVariable("indexId"))
                .map(RagHandler::document).collectList().flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> addText(ServerRequest request) {
        String indexId = request.pathVariable("indexId");
        return withTenant(request, t -> body(request).flatMap(b -> this.rag.addText(t, indexId, b))
                .flatMap(d -> AiResponses.created("/api/v1/rag/indexes/" + indexId + "/documents/" + d.id(), document(d))));
    }

    public Mono<ServerResponse> addFile(ServerRequest request) {
        String indexId = request.pathVariable("indexId");
        return withTenant(request, t -> request.multipartData().flatMap(parts -> {
            FilePart file = parts.toSingleValueMap().values().stream().filter(FilePart.class::isInstance).map(FilePart.class::cast)
                    .findFirst().orElse(null);
            if (file == null) {
                return Mono.error(AiException.badRequest("MISSING_PARAMETER", "a file part is mandatory"));
            }
            String mime = file.headers().getContentType() == null ? null : file.headers().getContentType().toString();
            return DataBufferUtils.join(file.content(), DocumentText.MAX_BYTES + 1)
                    .onErrorMap(org.springframework.core.io.buffer.DataBufferLimitException.class,
                            e -> AiException.badRequest("RAG_DOCUMENT_TOO_LARGE", "The file is larger than " + DocumentText.MAX_BYTES + " bytes"))
                    .map(buffer -> {
                        byte[] bytes = new byte[buffer.readableByteCount()];
                        buffer.read(bytes);
                        DataBufferUtils.release(buffer);
                        return bytes;
                    })
                    .defaultIfEmpty(new byte[0])
                    .flatMap(bytes -> this.rag.addFile(t, indexId, file.filename(), mime, bytes));
        }).flatMap(d -> AiResponses.created("/api/v1/rag/indexes/" + indexId + "/documents/" + d.id(), document(d))));
    }

    public Mono<ServerResponse> addTable(ServerRequest request) {
        String indexId = request.pathVariable("indexId");
        return withTenant(request, t -> body(request).flatMap(b -> this.rag.addTable(t, indexId, b))
                .flatMap(d -> AiResponses.created("/api/v1/rag/indexes/" + indexId + "/documents/" + d.id(), document(d))));
    }

    public Mono<ServerResponse> deleteDocument(ServerRequest request) {
        return withTenant(request, t -> this.rag.deleteDocument(t, request.pathVariable("indexId"), request.pathVariable("documentId"))
                .then(AiResponses.noContent()));
    }

    public Mono<ServerResponse> search(ServerRequest request) {
        return withTenant(request, t -> body(request).flatMap(b -> this.rag.search(t, request.pathVariable("indexId"), b)
                .map(h -> hit(h, null)).collectList()).flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> ask(ServerRequest request) {
        return withTenant(request, t -> body(request).flatMap(b -> this.rag.ask(t, request.pathVariable("indexId"), b))
                .map(RagHandler::answer).flatMap(AiResponses::ok));
    }
}

package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AiException;
import graal.systems.ai.LlmCaller;
import graal.systems.ai.LlmModel;
import graal.systems.ai.RagAnswer;
import graal.systems.ai.RagChunk;
import graal.systems.ai.RagDocument;
import graal.systems.ai.RagHit;
import graal.systems.ai.RagIndex;
import graal.systems.ai.adapter.DataQueryAdapter;
import graal.systems.ai.adapter.RagRepositoryAdapter;
import graal.systems.ai.port.LlmGatewayInputPort;
import graal.systems.ai.port.RagInputPort;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Le RAG d'un projet (F7.7, ADR 0080 §4).
 *
 * <h2>Droits</h2>
 * <p>Sur le PROJET de l'index : {@value #READ} pour lire, chercher et interroger ; {@value #WRITE} pour
 * ajouter ou retirer un document ; {@value #ADMIN} pour créer ou supprimer un index. {@value #ADMIN} sur
 * le locataire vaut pour tous ses projets. Un index que l'appelant ne lit pas est ABSENT (404), jamais
 * « interdit ». Interroger un index coûte des jetons au budget de SON projet : le droit de le lire
 * suffit, l'index est déjà ouvert à ce lecteur par son propriétaire.</p>
 *
 * <h2>Réponse sourcée</h2>
 * <p>Les morceaux retrouvés sont donnés au modèle numérotés ({@code [1]}, {@code [2]}…) avec la consigne
 * de ne répondre qu'à partir d'eux et de citer ses sources ; la réponse rend les extraits et les
 * numéros effectivement cités. Ce qui va au modèle passe par la passerelle : masquage et budget
 * compris.</p>
 */
@Service
public class RagManager implements RagInputPort {

    public static final String READ = "/rag/read";
    public static final String WRITE = "/rag/write";
    public static final String ADMIN = "/rag/admin";

    static final int EMBEDDING_BATCH = 32;
    static final Pattern CITATION = Pattern.compile("\\[(\\d{1,2})]");
    static final String SYSTEM_PROMPT = """
            Tu es l'assistant documentaire de graal. Réponds UNIQUEMENT à partir des extraits numérotés
            fournis. Cite chaque affirmation avec le numéro de son extrait entre crochets, par exemple [1].
            Si les extraits ne contiennent pas la réponse, dis-le simplement, sans rien inventer.
            Réponds dans la langue de la question.""";

    private final RagRepositoryAdapter repository;
    private final LlmGatewayInputPort gateway;
    private final DataQueryAdapter data;
    private final RbacService rbac;
    private final AiSettings settings;
    private Clock clock = Clock.systemUTC();

    public RagManager(RagRepositoryAdapter repository, LlmGatewayInputPort gateway, DataQueryAdapter data,
                      RbacService rbac, AiSettings settings) {
        this.repository = repository;
        this.gateway = gateway;
        this.data = data;
        this.rbac = rbac;
        this.settings = settings;
    }

    void clock(Clock clock) {
        this.clock = clock;
    }

    // --- droits ----------------------------------------------------------------------------------

    private Mono<Boolean> can(Tenant tenant, String projectId, String permission) {
        return this.rbac.hasAnyPermissions(tenant, List.of(
                Scope.of(CommonActions.TENANT, tenant.getId(), ADMIN),
                Scope.of("project", projectId, permission),
                Scope.of("project", projectId, ADMIN)));
    }

    /** L'index, si l'appelant a {@code permission} sur son projet ; 404 s'il ne le lit pas (qu'il existe ou non), 403 s'il le lit sans ce droit. */
    private Mono<RagIndex> index(Tenant tenant, String indexId, String permission) {
        return this.repository.findIndex(tenant.getId(), indexId)
                .filterWhen(index -> can(tenant, index.projectId(), READ))
                .switchIfEmpty(Mono.error(() -> AiException.notFound("RAG_INDEX_NOT_FOUND", "Index " + indexId + " does not exist")))
                // Qui LIT l'index sait qu'il existe : le refus d'écrire est alors un 403 nommé.
                .filterWhen(index -> READ.equals(permission) ? Mono.just(true) : can(tenant, index.projectId(), permission))
                .switchIfEmpty(Mono.error(() -> AiException.forbidden("UNAUTHORIZED", "You need " + permission + " on the project of index " + indexId)));
    }

    private Mono<LlmCaller> caller(RagIndex index) {
        return AiCallers.current().map(auth -> new LlmCaller(index.tenantId(), index.projectId(), AiCallers.principalType(auth),
                AiCallers.principalId(auth), null));
    }

    // --- index -----------------------------------------------------------------------------------

    @Override
    public Flux<RagIndex> findIndexes(Tenant tenant, String projectId) {
        if (StringUtils.isBlank(projectId)) {
            return this.rbac.doIfPermission(tenant, Scope.of(CommonActions.TENANT, tenant.getId(), ADMIN),
                    Flux.defer(() -> this.repository.findIndexes(tenant.getId(), null)));
        }
        return this.rbac.doIfAnyPermissions(tenant, List.of(
                        Scope.of(CommonActions.TENANT, tenant.getId(), ADMIN),
                        Scope.of("project", projectId, READ),
                        Scope.of("project", projectId, ADMIN)),
                Flux.defer(() -> this.repository.findIndexes(tenant.getId(), projectId)));
    }

    @Override
    public Mono<RagIndex> findIndex(Tenant tenant, String indexId) {
        return index(tenant, indexId, READ);
    }

    @Override
    public Mono<RagIndex> createIndex(Tenant tenant, Map<String, Object> body) {
        Object raw = body == null ? null : body.get("project_id");
        String projectId = raw instanceof String s && !s.isBlank() ? s : null;
        List<Scope> scopes = new ArrayList<>(List.of(Scope.of(CommonActions.TENANT, tenant.getId(), ADMIN)));
        if (projectId != null) {
            scopes.add(Scope.of("project", projectId, ADMIN));
        }
        return this.rbac.doIfAnyPermissions(tenant, scopes, Mono.defer(() -> {
            if (projectId == null) {
                return Mono.error(AiException.badRequest("MISSING_PARAMETER", "project_id is mandatory"));
            }
            String name = LlmAdminManager.requiredText(body, "name", 128);
            String description = LlmAdminManager.optionalText(body, "description", 2000);
            String model = LlmAdminManager.optionalText(body, "embedding_model", 128);
            if (model == null) {
                model = this.settings.defaultModel(LlmModel.EMBEDDING).orElse(null);
            }
            if (model == null) {
                return Mono.error(AiException.badRequest("MISSING_PARAMETER", "embedding_model is mandatory: no default embedding model is configured"));
            }
            Integer size = LlmAdminManager.optionalInt(body, "chunk_size", 200, 8000);
            Integer overlap = LlmAdminManager.optionalInt(body, "chunk_overlap", 0, 2000);
            Instant now = this.clock.instant();
            RagIndex index = new RagIndex(UUID.randomUUID().toString(), tenant.getId(), projectId, name, description, model, null,
                    size == null ? 1000 : size, overlap == null ? 150 : overlap, null, 0, 0, now, now);
            return this.repository.projectExists(tenant.getId(), projectId).flatMap(exists -> exists
                    ? this.repository.createIndex(index)
                    : Mono.error(AiException.badRequest("PROJECT_NOT_FOUND", "Project " + projectId + " does not exist")));
        }));
    }

    @Override
    public Mono<Void> deleteIndex(Tenant tenant, String indexId) {
        return index(tenant, indexId, ADMIN).flatMap(index -> this.repository.deleteIndex(tenant.getId(), indexId)).then();
    }

    // --- documents -------------------------------------------------------------------------------

    @Override
    public Flux<RagDocument> findDocuments(Tenant tenant, String indexId) {
        return index(tenant, indexId, READ).flatMapMany(index -> this.repository.findDocuments(tenant.getId(), indexId));
    }

    @Override
    @SuppressWarnings("unchecked")
    public Mono<RagDocument> addText(Tenant tenant, String indexId, Map<String, Object> body) {
        return index(tenant, indexId, WRITE).flatMap(index -> {
            String title = LlmAdminManager.requiredText(body, "title", 512);
            Object rawContent = body.get("content");
            if (!(rawContent instanceof String content) || content.isBlank()) {
                return Mono.error(AiException.badRequest("MISSING_PARAMETER", "content is mandatory"));
            }
            if (content.length() > DocumentText.MAX_BYTES) {
                return Mono.error(AiException.badRequest("RAG_DOCUMENT_TOO_LARGE", "content is too large"));
            }
            String source = LlmAdminManager.optionalText(body, "source", 2048);
            Map<String, Object> metadata = body.get("metadata") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            return ingest(index, title, source == null ? title : source, "text/plain", content, content.length(), metadata);
        });
    }

    @Override
    public Mono<RagDocument> addFile(Tenant tenant, String indexId, String filename, String mimeType, byte[] content) {
        return index(tenant, indexId, WRITE).flatMap(index -> {
            String text = DocumentText.extract(filename, mimeType, content);
            if (text.isBlank()) {
                return Mono.error(AiException.badRequest("RAG_DOCUMENT_EMPTY", "No text could be read from " + filename));
            }
            String name = StringUtils.defaultIfBlank(filename, "document");
            return ingest(index, name, name, StringUtils.defaultIfBlank(mimeType, "application/octet-stream"), text, content.length, Map.of());
        });
    }

    @Override
    public Mono<RagDocument> addTable(Tenant tenant, String indexId, Map<String, Object> body) {
        return index(tenant, indexId, WRITE).flatMap(index -> {
            String sql = LlmAdminManager.requiredText(body, "query", 20_000);
            String title = LlmAdminManager.optionalText(body, "title", 512);
            String warehouse = LlmAdminManager.optionalText(body, "datawarehouse_id", 255);
            Integer max = LlmAdminManager.optionalInt(body, "max_rows", 1, 5000);
            int limit = max == null ? 1000 : max;
            return this.data.query(tenant, warehouse, sql, limit).flatMap(result -> {
                if (result.rows().isEmpty()) {
                    return Mono.error(AiException.badRequest("RAG_DOCUMENT_EMPTY", "The query returned no row"));
                }
                StringBuilder text = new StringBuilder();
                for (List<Object> row : result.rows()) {
                    List<String> cells = new ArrayList<>();
                    for (int i = 0; i < row.size() && i < result.columns().size(); i++) {
                        cells.add(result.columns().get(i) + " : " + (row.get(i) == null ? "∅" : row.get(i)));
                    }
                    text.append(String.join(" ; ", cells)).append("\n\n");
                }
                Map<String, Object> metadata = new LinkedHashMap<>();
                metadata.put("query", sql);
                metadata.put("rows", result.rows().size());
                metadata.put("truncated", result.truncated());
                if (warehouse != null) {
                    metadata.put("datawarehouse_id", warehouse);
                }
                String name = title == null ? "Requête : " + StringUtils.abbreviate(sql.replaceAll("\\s+", " "), 120) : title;
                return ingest(index, name, "sql:" + StringUtils.abbreviate(sql.replaceAll("\\s+", " "), 1000), "text/x-sql-result",
                        text.toString(), text.length(), metadata);
            });
        });
    }

    @Override
    public Mono<Void> deleteDocument(Tenant tenant, String indexId, String documentId) {
        return index(tenant, indexId, WRITE)
                .flatMap(index -> this.repository.deleteDocument(tenant.getId(), indexId, documentId))
                .flatMap(deleted -> deleted ? Mono.<Void>empty()
                        : Mono.error(AiException.notFound("RAG_DOCUMENT_NOT_FOUND", "Document " + documentId + " does not exist")));
    }

    /** Découpe, calcule les vecteurs par la passerelle (par lots), fixe la dimension au premier document, écrit. */
    Mono<RagDocument> ingest(RagIndex index, String title, String source, String mimeType, String text, long size,
                             Map<String, Object> metadata) {
        List<String> pieces = Chunker.split(text, index.chunkSize(), index.chunkOverlap());
        if (pieces.isEmpty()) {
            return Mono.error(AiException.badRequest("RAG_DOCUMENT_EMPTY", "The document has no text"));
        }
        if (pieces.size() > 5000) {
            return Mono.error(AiException.badRequest("RAG_DOCUMENT_TOO_LARGE", "The document gives more than 5000 chunks"));
        }
        List<List<String>> batches = new ArrayList<>();
        for (int i = 0; i < pieces.size(); i += EMBEDDING_BATCH) {
            batches.add(pieces.subList(i, Math.min(pieces.size(), i + EMBEDDING_BATCH)));
        }
        return caller(index).flatMap(caller -> Flux.fromIterable(batches)
                .concatMap(batch -> this.gateway.embed(caller, index.embeddingModel(), batch, "rag.index"))
                .flatMapIterable(outcome -> outcome.vectors())
                .collectList()
                .flatMap(vectors -> {
                    int dimension = vectors.getFirst().length;
                    if (vectors.stream().anyMatch(v -> v.length != dimension)) {
                        return Mono.error(AiException.upstream("upstream_error", "The embedding model returned vectors of different sizes"));
                    }
                    Mono<RagIndex> fixed = index.dimension() == null
                            ? this.repository.fixDimension(index, dimension)
                            : Mono.just(index);
                    return fixed.flatMap(current -> {
                        if (current.dimension() != dimension) {
                            return Mono.error(AiException.badRequest("RAG_DIMENSION_MISMATCH", "The index holds vectors of size "
                                    + current.dimension() + ", the model returned " + dimension + ": was its embedding model changed?"));
                        }
                        String documentId = UUID.randomUUID().toString();
                        List<RagChunk> chunks = new ArrayList<>();
                        for (int i = 0; i < pieces.size(); i++) {
                            chunks.add(new RagChunk(UUID.randomUUID().toString(), index.tenantId(), index.id(), documentId, i, pieces.get(i), vectors.get(i)));
                        }
                        RagDocument document = new RagDocument(documentId, index.tenantId(), index.id(), title, source, mimeType, size,
                                chunks.size(), metadata, this.clock.instant());
                        return this.repository.saveDocument(document, chunks);
                    });
                }));
    }

    // --- recherche et réponse --------------------------------------------------------------------

    static int topK(Map<String, Object> body, int fallback) {
        Integer k = LlmAdminManager.optionalInt(body, "top_k", 1, 20);
        return k == null ? fallback : k;
    }

    @Override
    public Flux<RagHit> search(Tenant tenant, String indexId, Map<String, Object> body) {
        return index(tenant, indexId, READ).flatMapMany(index -> {
            String query = LlmAdminManager.requiredText(body, "query", 4000);
            int k = topK(body, 5);
            return retrieve(index, query, k, "rag.search");
        });
    }

    private Flux<RagHit> retrieve(RagIndex index, String query, int k, String operation) {
        if (index.dimension() == null) {
            return Flux.empty();
        }
        return caller(index).flatMap(caller -> this.gateway.embed(caller, index.embeddingModel(), List.of(query), operation))
                .flatMapMany(outcome -> this.repository.search(index, outcome.vectors().getFirst(), k));
    }

    @Override
    public Mono<RagAnswer> ask(Tenant tenant, String indexId, Map<String, Object> body) {
        return index(tenant, indexId, READ).flatMap(index -> {
            String question = LlmAdminManager.requiredText(body, "question", 4000);
            String model = LlmAdminManager.optionalText(body, "model", 128);
            int k = topK(body, 5);
            return retrieve(index, question, k, "rag.search").collectList().flatMap(hits -> {
                if (hits.isEmpty()) {
                    return Mono.just(new RagAnswer("Aucun extrait de l'index « " + index.name() + " » ne correspond à cette question.",
                            model, List.of(), List.of(), 0, 0));
                }
                StringBuilder context = new StringBuilder();
                for (int i = 0; i < hits.size(); i++) {
                    RagHit hit = hits.get(i);
                    context.append('[').append(i + 1).append("] ").append(hit.title()).append('\n').append(hit.content()).append("\n\n");
                }
                Map<String, Object> request = new LinkedHashMap<>();
                if (model != null) {
                    request.put("model", model);
                }
                request.put("temperature", 0);
                request.put("messages", List.of(
                        Map.of("role", "system", "content", SYSTEM_PROMPT),
                        Map.of("role", "user", "content", "Extraits :\n\n" + context + "Question : " + question)));
                return caller(index).flatMap(caller -> this.gateway.complete(caller, request, "rag.chat"))
                        .map(outcome -> new RagAnswer(outcome.text(), outcome.model(), hits, citations(outcome.text(), hits.size()),
                                outcome.promptTokens(), outcome.completionTokens()));
            });
        });
    }

    /** Les numéros d'extraits cités par la réponse, dans l'ordre, sans doublon ni numéro hors bornes. */
    static List<Integer> citations(String answer, int count) {
        LinkedHashSet<Integer> cited = new LinkedHashSet<>();
        Matcher m = CITATION.matcher(answer == null ? "" : answer);
        while (m.find()) {
            int n = Integer.parseInt(m.group(1));
            if (n >= 1 && n <= count) {
                cited.add(n);
            }
        }
        return new ArrayList<>(cited);
    }
}

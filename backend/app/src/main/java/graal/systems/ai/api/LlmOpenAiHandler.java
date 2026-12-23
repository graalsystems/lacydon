package graal.systems.ai.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.port.LlmGatewayInputPort;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The OpenAI-compatible API of the gateway, under {@code /api/v1/llm/v1/}: an OpenAI client plugs into it
 * with its base URL ({@code https://app.<domain>/api/v1/llm/v1}) and its key (a project key
 * {@code gk1.…}). With a graal token, the project is named by the {@value #PROJECT_HEADER} header.
 */
@Component
public class LlmOpenAiHandler {

    public static final String PROJECT_HEADER = "X-Graal-Project";
    public static final String PII_HEADER = "X-Graal-Pii-Masked";

    private final LlmGatewayInputPort gateway;
    private final AiTenantResolver tenants;

    public LlmOpenAiHandler(LlmGatewayInputPort gateway, AiTenantResolver tenants) {
        this.gateway = gateway;
        this.tenants = tenants;
    }

    static String project(ServerRequest request) {
        String header = request.headers().firstHeader(PROJECT_HEADER);
        return header != null && !header.isBlank() ? header.trim() : request.queryParam("project_id").orElse(null);
    }

    @SuppressWarnings("unchecked")
    static Mono<Map<String, Object>> body(ServerRequest request) {
        return request.bodyToMono(Map.class).map(m -> (Map<String, Object>) m).defaultIfEmpty(new LinkedHashMap<>());
    }

    /** {@code POST /llm/v1/chat/completions} ({@code createChatCompletion}). */
    public Mono<ServerResponse> chatCompletions(ServerRequest request) {
        return this.tenants.tenant(request).flatMap(tenant -> body(request).flatMap(body -> {
                    if (Boolean.TRUE.equals(body.get("stream"))) {
                        return this.gateway.chatStream(tenant, project(request), body)
                                .flatMap(flux -> ServerResponse.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                                        .body(flux.map(data -> ServerSentEvent.builder(data).build()), ServerSentEvent.class));
                    }
                    return this.gateway.chat(tenant, project(request), body)
                            .flatMap(outcome -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                                    .header(PII_HEADER, String.valueOf(outcome.piiMasked()))
                                    .bodyValue(outcome.response()));
                }))
                .onErrorResume(e -> AiResponses.openAiError(request, e));
    }

    /** {@code POST /llm/v1/embeddings} ({@code createEmbedding}). */
    public Mono<ServerResponse> embeddings(ServerRequest request) {
        return this.tenants.tenant(request)
                .flatMap(tenant -> body(request).flatMap(body -> this.gateway.embeddings(tenant, project(request), body)))
                .flatMap(AiResponses::ok)
                .onErrorResume(e -> AiResponses.openAiError(request, e));
    }

    /** {@code GET /llm/v1/models} ({@code listLlmModels}). */
    public Mono<ServerResponse> models(ServerRequest request) {
        return this.tenants.tenant(request)
                .flatMap(tenant -> this.gateway.models(tenant, project(request)))
                .flatMap(AiResponses::ok)
                .onErrorResume(e -> AiResponses.openAiError(request, e));
    }
}

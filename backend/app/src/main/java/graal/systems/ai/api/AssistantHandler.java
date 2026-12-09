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
import graal.systems.ai.port.AssistantInputPort;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.Map;

import static graal.systems.ai.api.LlmOpenAiHandler.body;

/** Les assistants : {@code POST /assist/code}, {@code POST /graphs/generate}, {@code POST /assist/tables/describe}. */
@Component
public class AssistantHandler {

    private final AssistantInputPort assistants;
    private final AiTenantResolver tenants;

    public AssistantHandler(AssistantInputPort assistants, AiTenantResolver tenants) {
        this.assistants = assistants;
        this.tenants = tenants;
    }

    private static Map<String, Object> usage(int prompt, int completion) {
        return Map.of("prompt_tokens", prompt, "completion_tokens", completion, "total_tokens", prompt + completion);
    }

    public Mono<ServerResponse> code(ServerRequest request) {
        return this.tenants.tenant(request).flatMap(t -> body(request).flatMap(b -> this.assistants.assistCode(t, b)))
                .flatMap(a -> {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("mode", a.mode());
                    out.put("language", a.language());
                    out.put("text", a.text());
                    out.put("model", a.model());
                    out.put("usage", usage(a.promptTokens(), a.completionTokens()));
                    return AiResponses.ok(out);
                })
                .onErrorResume(AiException.class, AiResponses::graalError);
    }

    public Mono<ServerResponse> pipeline(ServerRequest request) {
        return this.tenants.tenant(request).flatMap(t -> body(request).flatMap(b -> this.assistants.generatePipeline(t, b)))
                .flatMap(p -> {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("status", p.status());
                    out.put("dag", p.dag());
                    out.put("report", p.report());
                    out.put("error", p.error());
                    out.put("model", p.model());
                    out.put("attempts", p.attempts());
                    out.put("history", p.history());
                    return AiResponses.ok(out);
                })
                .onErrorResume(AiException.class, AiResponses::graalError);
    }

    public Mono<ServerResponse> describe(ServerRequest request) {
        return this.tenants.tenant(request).flatMap(t -> body(request).flatMap(b -> this.assistants.describeTable(t, b)))
                .flatMap(d -> {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("table_id", d.tableId());
                    out.put("table", d.table());
                    out.put("description", d.description());
                    out.put("status", d.status());
                    out.put("profile", d.profile());
                    out.put("sample_rows", d.sampleRows());
                    out.put("sample_error", d.sampleError());
                    out.put("model", d.model());
                    return AiResponses.ok(out);
                })
                .onErrorResume(AiException.class, AiResponses::graalError);
    }
}

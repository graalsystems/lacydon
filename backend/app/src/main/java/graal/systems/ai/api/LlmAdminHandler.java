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
import graal.systems.ai.port.LlmAdminInputPort;
import graal.systems.core.Tenant;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.function.Function;

import static graal.systems.ai.api.LlmOpenAiHandler.body;

/** L'administration de la passerelle : fournisseurs, modèles, clés, budgets, journal d'usage. */
@Component
public class LlmAdminHandler {

    private final LlmAdminInputPort admin;
    private final AiTenantResolver tenants;

    public LlmAdminHandler(LlmAdminInputPort admin, AiTenantResolver tenants) {
        this.admin = admin;
        this.tenants = tenants;
    }

    private Mono<ServerResponse> withTenant(ServerRequest request, Function<Tenant, Mono<ServerResponse>> work) {
        return this.tenants.tenant(request).flatMap(work).onErrorResume(AiException.class, AiResponses::graalError);
    }

    // --- fournisseurs ----------------------------------------------------------------------------

    public Mono<ServerResponse> findProviders(ServerRequest request) {
        return withTenant(request, t -> this.admin.findProviders(t).map(AiViews::provider).collectList().flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> findProvider(ServerRequest request) {
        return withTenant(request, t -> this.admin.findProvider(t, request.pathVariable("providerId")).map(AiViews::provider).flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> createProvider(ServerRequest request) {
        return withTenant(request, t -> body(request).flatMap(b -> this.admin.createProvider(t, b))
                .flatMap(p -> AiResponses.created("/api/v1/llm/providers/" + p.id(), AiViews.provider(p))));
    }

    public Mono<ServerResponse> updateProvider(ServerRequest request) {
        return withTenant(request, t -> body(request).flatMap(b -> this.admin.updateProvider(t, request.pathVariable("providerId"), b))
                .map(AiViews::provider).flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> deleteProvider(ServerRequest request) {
        return withTenant(request, t -> this.admin.deleteProvider(t, request.pathVariable("providerId")).then(AiResponses.noContent()));
    }

    public Mono<ServerResponse> checkProvider(ServerRequest request) {
        return withTenant(request, t -> this.admin.checkProvider(t, request.pathVariable("providerId"))
                .flatMap(check -> AiResponses.ok(java.util.Map.of("reachable", check.reachable(), "models", check.models(),
                        "error", check.error() == null ? "" : check.error()))));
    }

    // --- modèles ---------------------------------------------------------------------------------

    public Mono<ServerResponse> findModels(ServerRequest request) {
        return withTenant(request, t -> this.admin.findModels(t).map(AiViews::model).collectList().flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> findModel(ServerRequest request) {
        return withTenant(request, t -> this.admin.findModel(t, request.pathVariable("modelId")).map(AiViews::model).flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> createModel(ServerRequest request) {
        return withTenant(request, t -> body(request).flatMap(b -> this.admin.createModel(t, b))
                .flatMap(m -> AiResponses.created("/api/v1/llm/models/" + m.id(), AiViews.model(m))));
    }

    public Mono<ServerResponse> updateModel(ServerRequest request) {
        return withTenant(request, t -> body(request).flatMap(b -> this.admin.updateModel(t, request.pathVariable("modelId"), b))
                .map(AiViews::model).flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> deleteModel(ServerRequest request) {
        return withTenant(request, t -> this.admin.deleteModel(t, request.pathVariable("modelId")).then(AiResponses.noContent()));
    }

    // --- clés ------------------------------------------------------------------------------------

    public Mono<ServerResponse> findKeys(ServerRequest request) {
        return withTenant(request, t -> this.admin.findKeys(t, request.queryParam("project_id").orElse(null))
                .map(AiViews::key).collectList().flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> createKey(ServerRequest request) {
        return withTenant(request, t -> body(request).flatMap(b -> this.admin.createKey(t, b))
                .flatMap(k -> AiResponses.created("/api/v1/llm/keys/" + k.key().id(), AiViews.createdKey(k))));
    }

    public Mono<ServerResponse> revokeKey(ServerRequest request) {
        return withTenant(request, t -> this.admin.revokeKey(t, request.pathVariable("keyId")).then(AiResponses.noContent()));
    }

    // --- budgets ---------------------------------------------------------------------------------

    public Mono<ServerResponse> findBudgets(ServerRequest request) {
        return withTenant(request, t -> this.admin.findBudgets(t).map(AiViews::budget).collectList().flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> findBudget(ServerRequest request) {
        return withTenant(request, t -> this.admin.findBudget(t, request.pathVariable("projectId")).map(AiViews::budgetView).flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> saveBudget(ServerRequest request) {
        return withTenant(request, t -> body(request).flatMap(b -> this.admin.saveBudget(t, request.pathVariable("projectId"), b))
                .map(AiViews::budgetView).flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> deleteBudget(ServerRequest request) {
        return withTenant(request, t -> this.admin.deleteBudget(t, request.pathVariable("projectId")).then(AiResponses.noContent()));
    }

    // --- journal ---------------------------------------------------------------------------------

    public Mono<ServerResponse> findUsages(ServerRequest request) {
        Instant since;
        int limit;
        try {
            since = request.queryParam("since").map(Instant::parse).orElse(null);
            limit = request.queryParam("limit").map(Integer::parseInt).orElse(200);
        } catch (DateTimeParseException | NumberFormatException e) {
            return AiResponses.graalError(AiException.badRequest("WRONG_TYPE_PARAMETER", "since must be an ISO-8601 instant and limit an integer"));
        }
        return withTenant(request, t -> this.admin.findUsages(t, request.queryParam("project_id").orElse(null), since, limit)
                .map(AiViews::usage).collectList().flatMap(AiResponses::ok));
    }
}

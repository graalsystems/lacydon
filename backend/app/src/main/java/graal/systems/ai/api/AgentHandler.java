package graal.systems.ai.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AgentApproval;
import graal.systems.ai.AgentEvent;
import graal.systems.ai.AgentPolicy;
import graal.systems.ai.AiException;
import graal.systems.ai.port.AgentAdminInputPort;
import graal.systems.core.Tenant;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

import static graal.systems.ai.api.AiResponses.iso;
import static graal.systems.ai.api.LlmOpenAiHandler.body;

/** Les écrans « Agents » et « Validations » : politiques, révocation, validations, fil des appels (SSE). */
@Component
public class AgentHandler {

    private final AgentAdminInputPort agents;
    private final AiTenantResolver tenants;

    public AgentHandler(AgentAdminInputPort agents, AiTenantResolver tenants) {
        this.agents = agents;
        this.tenants = tenants;
    }

    private Mono<ServerResponse> withTenant(ServerRequest request, Function<Tenant, Mono<ServerResponse>> work) {
        return this.tenants.tenant(request).flatMap(work).onErrorResume(AiException.class, AiResponses::graalError);
    }

    static Map<String, Object> policy(AgentPolicy p) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", p.id());
        out.put("principal_id", p.principalId());
        out.put("name", p.name());
        out.put("description", p.description());
        out.put("allowed_operations", p.allowedOperations());
        out.put("allowed_projects", p.allowedProjects());
        out.put("max_requests_per_hour", p.maxRequestsPerHour());
        out.put("active_hours", p.activeHours() == null ? null
                : Map.of("from", p.activeHours().from(), "to", p.activeHours().to(), "days", p.activeHours().days()));
        out.put("approval_operations", p.approvalOperations());
        out.put("compute_limits", computeLimits(p.computeLimits()));
        out.put("revoked", iso(p.revoked()));
        out.put("revoked_by", p.revokedBy());
        out.put("revoked_reason", p.revokedReason());
        out.put("created_by", p.createdBy());
        out.put("created", iso(p.created()));
        out.put("updated", iso(p.updated()));
        return out;
    }

    /** Les garde-fous de calcul (2026-12-05) ; absents = {@code null}, comme les autres bornes de la politique. */
    static Map<String, Object> computeLimits(graal.systems.ai.ComputeLimits c) {
        if (c == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("allowed_instance_types", c.allowedInstanceTypes());
        out.put("allowed_job_types", c.allowedJobTypes());
        out.put("max_run_duration_seconds", c.maxRunDurationSeconds());
        out.put("max_concurrent_runs", c.maxConcurrentRuns());
        out.put("max_run_cost", c.maxRunCost());
        out.put("max_daily_cost", c.maxDailyCost());
        return out;
    }

    Map<String, Object> approval(AgentApproval a, boolean withBody) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", a.id());
        out.put("principal_id", a.principalId());
        out.put("policy_id", a.policyId());
        out.put("operation_id", a.operationId());
        out.put("method", a.method());
        out.put("path", a.path());
        out.put("query", a.query());
        out.put("project_id", a.projectId());
        out.put("status", a.status());
        out.put("summary", a.summary());
        out.put("requested", iso(a.requested()));
        out.put("expires", iso(a.expires()));
        out.put("decided_by", a.decidedBy());
        out.put("decided_at", iso(a.decidedAt()));
        out.put("comment", a.comment());
        out.put("consumed_at", iso(a.consumedAt()));
        out.put("outcome_status", a.outcomeStatus());
        if (withBody) {
            out.put("content_type", a.contentType());
            out.put("body", this.agents.bodyOf(a));
        }
        return out;
    }

    static Map<String, Object> event(AgentEvent e) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", e.id());
        out.put("principal_id", e.principalId());
        out.put("policy_id", e.policyId());
        out.put("operation_id", e.operationId());
        out.put("method", e.method());
        out.put("path", e.path());
        out.put("project_id", e.projectId());
        out.put("outcome", e.outcome());
        out.put("status", e.status());
        out.put("reason", e.reason());
        out.put("approval_id", e.approvalId());
        out.put("created", iso(e.created()));
        return out;
    }

    // --- politiques ------------------------------------------------------------------------------

    public Mono<ServerResponse> findPolicies(ServerRequest request) {
        return withTenant(request, t -> this.agents.findPolicies(t).map(AgentHandler::policy).collectList().flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> createPolicy(ServerRequest request) {
        return withTenant(request, t -> body(request).flatMap(b -> this.agents.createPolicy(t, b))
                .flatMap(p -> AiResponses.created("/api/v1/agent-policies/" + p.id(), policy(p))));
    }

    public Mono<ServerResponse> findPolicy(ServerRequest request) {
        return withTenant(request, t -> this.agents.findPolicy(t, request.pathVariable("policyId")).map(AgentHandler::policy).flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> updatePolicy(ServerRequest request) {
        return withTenant(request, t -> body(request).flatMap(b -> this.agents.updatePolicy(t, request.pathVariable("policyId"), b))
                .map(AgentHandler::policy).flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> deletePolicy(ServerRequest request) {
        return withTenant(request, t -> this.agents.deletePolicy(t, request.pathVariable("policyId")).then(AiResponses.noContent()));
    }

    public Mono<ServerResponse> revoke(ServerRequest request) {
        return withTenant(request, t -> body(request).flatMap(b -> this.agents.revoke(t, request.pathVariable("policyId"), b))
                .map(AgentHandler::policy).flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> restore(ServerRequest request) {
        return withTenant(request, t -> this.agents.restore(t, request.pathVariable("policyId")).map(AgentHandler::policy).flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> findAgents(ServerRequest request) {
        return withTenant(request, t -> this.agents.findAgents(t).map(a -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("principal_id", a.principalId());
            out.put("name", a.name());
            out.put("governed", a.policy() != null);
            out.put("revoked", a.policy() != null && a.policy().revoked() != null);
            out.put("policy", a.policy() == null ? null : policy(a.policy()));
            out.put("last_seen", iso(a.lastSeen()));
            out.put("calls_last_hour", a.callsLastHour());
            out.put("denied_last_hour", a.deniedLastHour());
            out.put("pending_approvals", a.pendingApprovals());
            return out;
        }).collectList().flatMap(AiResponses::ok));
    }

    // --- validations -----------------------------------------------------------------------------

    public Mono<ServerResponse> findApprovals(ServerRequest request) {
        return withTenant(request, t -> this.agents.findApprovals(t, request.queryParam("status").orElse(null), request.queryParam("project_id").orElse(null))
                .map(a -> approval(a, false)).collectList().flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> findApproval(ServerRequest request) {
        return withTenant(request, t -> this.agents.findApproval(t, request.pathVariable("approvalId")).map(a -> approval(a, true)).flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> approve(ServerRequest request) {
        return withTenant(request, t -> body(request).flatMap(b -> this.agents.decide(t, request.pathVariable("approvalId"), true, b))
                .map(a -> approval(a, false)).flatMap(AiResponses::ok));
    }

    public Mono<ServerResponse> reject(ServerRequest request) {
        return withTenant(request, t -> body(request).flatMap(b -> this.agents.decide(t, request.pathVariable("approvalId"), false, b))
                .map(a -> approval(a, false)).flatMap(AiResponses::ok));
    }

    // --- fil des appels --------------------------------------------------------------------------

    public Mono<ServerResponse> findEvents(ServerRequest request) {
        Instant since;
        int limit;
        try {
            since = request.queryParam("since").map(Instant::parse).orElse(null);
            limit = request.queryParam("limit").map(Integer::parseInt).orElse(200);
        } catch (DateTimeParseException | NumberFormatException e) {
            return AiResponses.graalError(AiException.badRequest("WRONG_TYPE_PARAMETER", "since must be an ISO-8601 instant and limit an integer"));
        }
        return withTenant(request, t -> this.agents.findEvents(t, request.queryParam("principal_id").orElse(null),
                request.queryParam("project_id").orElse(null), since, limit).map(AgentHandler::event).collectList().flatMap(AiResponses::ok));
    }

    /**
     * {@code GET /agent-activity/stream} : le fil en direct, en SSE. Le droit est vérifié à l'ouverture
     * (refus : 403 nommé, avant tout octet) ; un commentaire {@code keep-alive} part toutes les 20 s pour
     * que les relais ne coupent pas une connexion calme.
     */
    public Mono<ServerResponse> stream(ServerRequest request) {
        return withTenant(request, t -> this.agents.stream(t, request.queryParam("project_id").orElse(null))
                .flatMap(flux -> ServerResponse.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                    // Le fil d'abord (abonné avant tout octet), puis un commentaire immédiat qui pousse les en-têtes.
                    .body(Flux.merge(
                            flux.map(e -> ServerSentEvent.builder(event(e)).id(e.id()).event("agent-call").build()),
                            Mono.just(ServerSentEvent.<Map<String, Object>>builder().comment("connected").build()),
                            Flux.interval(Duration.ofSeconds(20)).map(i -> ServerSentEvent.<Map<String, Object>>builder().comment("keep-alive").build())),
                            ServerSentEvent.class)));
    }
}

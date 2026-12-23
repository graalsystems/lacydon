package graal.systems.app.agents;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.metrics.GraalMeter;
import io.micrometer.core.instrument.MeterRegistry;
import graal.systems.ai.AgentDecision;
import graal.systems.ai.AgentDenialTrail;
import graal.systems.ai.AgentRequest;
import graal.systems.ai.domain.LlmKeys;
import graal.systems.ai.port.AgentGovernanceInputPort;
import graal.systems.app.audit.AuditRoutes;
import graal.systems.core.AuthenticationType;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalAuthentication;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.iceberg.RunTokenAuthenticator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Agent governance applied to EVERY request of a machine token under {@code /api/v1} (ADR 0080
 * §6, F8.3 to F8.6): the agent's policy is re-read from the database on each request — a revocation applies to
 * the next request.
 *
 * <h2>Where</h2>
 * <p>Order {@value #ORDER}: after the security chain (-100), which authenticated the token, and after the
 * audit log (0), which therefore also sees the refusals and the 202s of this filter.</p>
 *
 * <h2>Who</h2>
 * <p>A {@code CLIENT} token of a tenant realm: identity, Application, MCP agent. Not a platform
 * internal token ({@code RbacService#isPlatformAdministrator}), nor a run token (Iceberg
 * facade), nor a gateway project key (which only serves the gateway): these are not
 * agents.</p>
 *
 * <h2>What</h2>
 * <p>The operation is that of the contract ({@link AuditRoutes}, like the audit log); the project, that of the
 * path, failing that the {@code X-Graal-Project} header. An action subject to approval is FROZEN here (body
 * read, limited to 1 MiB, sealed) before anything executes it; replayed with {@code X-Graal-Approval}, its body
 * is re-read, compared to the approved digest, then handed as is to the handler.</p>
 */
@Slf4j
@Component
public class AgentPolicyWebFilter implements WebFilter, Ordered {

    public static final int ORDER = 10;
    public static final String APPROVAL_HEADER = "X-Graal-Approval";
    public static final String PROJECT_HEADER = "X-Graal-Project";
    static final String PREFIX = "/api/v1/";
    static final MediaType ERROR = MediaType.parseMediaType("application/vnd.graal.systems.v1.error+json;charset=UTF-8");
    static final int MAX_BODY = 1024 * 1024;

    private final ObjectProvider<AgentGovernanceInputPort> governance;
    private final AuditRoutes routes = AuditRoutes.fromContract();
    private final JsonMapper json;
    private final RbacService rbac;

    public AgentPolicyWebFilter(ObjectProvider<AgentGovernanceInputPort> governance, JsonMapper json, RbacService rbac) {
        this.governance = governance;
        this.json = json;
        this.rbac = rbac;
    }

    /** {@code graal.agent.decisions{decision}} ; optional. */
    private MeterRegistry meterRegistry = GraalMeter.noop();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    /** The APPLIED decision: {@code ungoverned}, {@code allow}, {@code replay}, {@code deny}, {@code approval}. */
    private void countDecision(String decision) {
        GraalMeter.AGENT_DECISIONS.counter(this.meterRegistry, decision).increment();
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        AgentGovernanceInputPort port = this.governance.getIfAvailable();
        if (port == null || !path.startsWith(PREFIX)) {
            return chain.filter(exchange);
        }
        return ReactiveSecurityContextHolder.getContext()
                .map(context -> Optional.ofNullable(context.getAuthentication()))
                .defaultIfEmpty(Optional.empty())
                .flatMap(authentication -> authentication.filter(InternalAuthentication.class::isInstance)
                        .map(InternalAuthentication.class::cast)
                        .filter(this::governed)
                        // A platform internal token (platform-admin of the admin realm) is not an agent:
                        // RbacService is the one that says so (PlatformAdministratorOnlyTest), never the issuer read here.
                        .map(agent -> this.rbac.isPlatformAdministrator()
                                .flatMap(platform -> platform ? chain.filter(exchange) : handle(exchange, chain, port, agent, path)))
                        .orElseGet(() -> chain.filter(exchange)));
    }

    /** A machine token of a tenant, which is neither internal, nor a run token, nor a gateway key. */
    boolean governed(InternalAuthentication auth) {
        if (!AuthenticationType.CLIENT.equals(auth.getType()) || auth.isAdmin() || auth.getTenantId() == null
                || !(auth.getPrincipal() instanceof Jwt jwt)) {
            return false;
        }
        String issuer = jwt.getClaimAsString("iss");
        if (issuer == null || LlmKeys.ISSUER.equals(issuer) || RunTokenAuthenticator.ISSUER.equals(issuer)) {
            return false;
        }
        return AbstractRbacService.principalIdOf(auth) != null;
    }

    private Mono<Void> handle(ServerWebExchange exchange, WebFilterChain chain, AgentGovernanceInputPort port,
                              InternalAuthentication agent, String path) {
        ServerHttpRequest request = exchange.getRequest();
        AuditRoutes.Route route = this.routes.resolve(request.getMethod(), path, request.getQueryParams());
        String project = route.projectId() != null ? route.projectId() : request.getHeaders().getFirst(PROJECT_HEADER);
        AgentRequest r = new AgentRequest(agent.getTenantId(), AbstractRbacService.principalIdOf(agent), route.operationId(),
                request.getMethod().name(), path, request.getURI().getRawQuery(), project, request.getHeaders().getFirst(APPROVAL_HEADER));
        // Governance switched off by its flag (domain or storage of the ai module): the ports answer 501, and
        // the API stays served as before it. Any OTHER failure (database) opens nothing: it propagates.
        return port.decide(r).onErrorResume(FeatureDisabledException.class, e -> Mono.just(AgentDecision.ungoverned())).flatMap(d -> switch (d.kind()) {
            case UNGOVERNED, ALLOW -> proceed(exchange, chain, port, r, d, null);
            case DENY -> refuse(exchange, port, r, d);
            case APPROVAL -> body(request).flatMap(body -> port.requestApproval(r, d, body, request.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE)))
                    .flatMap(frozen -> frozen.kind() == AgentDecision.Kind.DENY ? refuse(exchange, port, r, frozen) : pending(exchange, port, r, frozen));
            case REPLAY -> body(request).flatMap(body -> port.consumeApproval(r, d, body)
                    .flatMap(replay -> replay.kind() == AgentDecision.Kind.REPLAY
                            ? proceed(exchange, chain, port, r, replay, body)
                            : refuse(exchange, port, r, replay)));
        });
    }

    /** The request body, bounded: beyond that, an empty array that will fail the digest, never a saturated memory. */
    static Mono<byte[]> body(ServerHttpRequest request) {
        return DataBufferUtils.join(request.getBody(), MAX_BODY + 1)
                .map(buffer -> {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes);
                    DataBufferUtils.release(buffer);
                    return bytes;
                })
                .onErrorResume(org.springframework.core.io.buffer.DataBufferLimitException.class, e -> Mono.just(new byte[MAX_BODY + 1]))
                .defaultIfEmpty(new byte[0]);
    }

    private Mono<Void> proceed(ServerWebExchange exchange, WebFilterChain chain, AgentGovernanceInputPort port, AgentRequest r,
                               AgentDecision d, byte[] body) {
        countDecision(GraalMeter.lower(d.kind().name()));
        AtomicBoolean recorded = new AtomicBoolean();
        // A refusal from the compute guardrails (run launch) occurs AFTER this filter, in the handler: it
        // notes it here, and the feed line says `denied` and the AGENT_* code rather than `allowed` followed by a 403.
        AgentDenialTrail trail = new AgentDenialTrail();
        exchange.getResponse().beforeCommit(() -> {
            if (recorded.compareAndSet(false, true)) {
                HttpStatusCode code = exchange.getResponse().getStatusCode();
                AgentDenialTrail.Denial denial = trail.denial();
                AgentDecision recordedDecision = denial == null ? d
                        : AgentDecision.deny(d.policyId(), denial.status(), denial.code(), denial.message(), null);
                port.record(r, recordedDecision, code == null ? 200 : code.value()).subscribe(null, e -> log.debug("Agent feed unavailable: {}", e.toString()));
            }
            return Mono.empty();
        });
        if (body == null) {
            return chain.filter(exchange).contextWrite(context -> context.put(AgentDenialTrail.KEY, trail));
        }
        ServerHttpRequest replayed = new ServerHttpRequestDecorator(exchange.getRequest()) {
            @Override
            public Flux<DataBuffer> getBody() {
                return Flux.defer(() -> Flux.just(exchange.getResponse().bufferFactory().wrap(body)));
            }
        };
        return chain.filter(exchange.mutate().request(replayed).build()).contextWrite(context -> context.put(AgentDenialTrail.KEY, trail));
    }

    private Mono<Void> refuse(ServerWebExchange exchange, AgentGovernanceInputPort port, AgentRequest r, AgentDecision d) {
        countDecision("deny");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", d.code());
        body.put("message", d.message());
        if (d.approvalId() != null) {
            body.put("approval_id", d.approvalId());
        }
        if (d.retryAfterSeconds() != null) {
            exchange.getResponse().getHeaders().set(HttpHeaders.RETRY_AFTER, String.valueOf(d.retryAfterSeconds()));
        }
        return write(exchange, d.status(), ERROR, body).then(port.record(r, d, d.status()));
    }

    private Mono<Void> pending(ServerWebExchange exchange, AgentGovernanceInputPort port, AgentRequest r, AgentDecision d) {
        countDecision("approval");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "approval_required");
        body.put("message", d.message());
        body.put("approval_id", d.approvalId());
        body.put("status", "pending");
        body.put("approval_url", "/api/v1/approvals/" + d.approvalId());
        body.put("replay_header", APPROVAL_HEADER);
        return write(exchange, 202, MediaType.APPLICATION_JSON, body).then(port.record(r, d, 202));
    }

    private Mono<Void> write(ServerWebExchange exchange, int status, MediaType type, Map<String, Object> body) {
        exchange.getResponse().setStatusCode(HttpStatusCode.valueOf(status));
        exchange.getResponse().getHeaders().setContentType(type);
        byte[] bytes = this.json.writeValueAsBytes(body);
        return exchange.getResponse().writeWith(Mono.just(exchange.getResponse().bufferFactory().wrap(bytes)));
    }
}

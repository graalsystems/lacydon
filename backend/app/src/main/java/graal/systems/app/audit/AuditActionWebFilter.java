package graal.systems.app.audit;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.disabled.ContractOperations;
import graal.systems.app.telemetry.RequestIdWebFilter;
import graal.systems.core.ForbiddenException;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.InternalException;
import graal.systems.core.RefusedException;
import graal.systems.core.SignatureAuthenticationToken;
import graal.systems.core.date.InstantFactory;
import graal.systems.iam.AuditAction;
import graal.systems.iam.port.AuditActionManagerInputPort;
import graal.systems.security.audit.AuditTrail;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.core.metrics.GraalMeter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.reactivestreams.Publisher;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.temporal.ChronoUnit;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * <strong>The SINGLE write point of the action audit log</strong> (R2.4, review of
 * 2026-09-28 §1.10): one {@code s_iam.audit_action} row per WRITE operation of the API
 * ({@code POST}, {@code PUT}, {@code PATCH}, {@code DELETE} under {@code /api/v1}) and per RBAC
 * REFUSAL, whatever the method.
 *
 * <h2>Where, and why there</h2>
 * <p>A {@link WebFilter} of order {@value #ORDER}, hence AFTER the security chain
 * ({@code WebFilterChainProxy}, order -100): the security context is set, the caller is
 * known. No handler has to remember it. The row is written when the response leaves
 * ({@code beforeCommit}), including when an error handler is the one writing it — that is the
 * only way to know the status of a failed request, since the {@code WebExceptionHandler}s
 * run outside the filter chain.</p>
 *
 * <h2>What is written, what never is</h2>
 * <ul>
 *   <li>who: type ({@code USER} = console token, {@code CLIENT} = any other token — MCP agent,
 *       Application, identity —, {@code DEVICE}), identifier under which RBAC checks it,
 *       user or client name, {@code azp};</li>
 *   <li>what: contract operation, action ({@code /job/create}), resource, project, method,
 *       path <strong>without its query</strong>; for a successful creation, the {@code id} read from the
 *       response (the only field read from a body);</li>
 *   <li>result: {@code ALLOWED} or {@code DENIED} (RBAC refusal), HTTP status; request identifier
 *       = the {@code traceId} of the request, that of the {@code X-Request-Id} response header
 *       ({@link RequestIdWebFilter}; without a trace, the Reactor Netty identifier) — since 2026-10-19,
 *       the CALLER's {@code X-Request-ID} header is no longer taken over (the caller chose it); IP from
 *       {@code X-Real-IP} (rule 10: never {@code X-Forwarded-For}).</li>
 *   <li><strong>Never</strong>: request body, query, header, token, secret.</li>
 * </ul>
 *
 * <h2>Nothing gets lost under load (F8.10, 2026-10-10)</h2>
 * <p>The response <strong>waits</strong> for its row: the insert is the {@code beforeCommit} of the
 * response, nothing goes to the caller before the row is committed to the database. Under load, the
 * request waits for a connection from the R2DBC pool like any other read — it slows down, it no
 * longer loses its trace (before 2026-10-10: write fired without being awaited, DROPPED beyond
 * 256 in flight). A transient error (pool exhausted, lock, network cut) is retried
 * {@value #RETRIES} times with backoff. A loss remains possible if the database is unavailable beyond
 * the retries: it is visible ({@code ERROR} log carrying the ENTIRE row in JSON, prefix
 * {@code AUDIT_LOST}, hence in Loki; counter {@code graal.audit.actions{outcome="lost"}}) and the
 * response is sent anyway — the effect of a write has already happened, refusing it would be lying.
 * Only exception: a client that disconnects before the response ({@code 499}), whose row is written
 * without being awaited (there is no response left to hold back).</p>
 *
 * <h2>Reads (F8.10, 2026-10-10)</h2>
 * <p>Every authenticated {@code GET}/{@code HEAD} under {@code /api/v1} leaves its row
 * ({@code kind = READ}), allowed or not: who read what, when, from where. Can be switched off with
 * {@code graal.audit.reads.enabled} ({@code GRAAL_AUDIT_READS}, {@code true} by default); when off,
 * only REFUSED reads are still logged, as before.</p>
 *
 * <h2>Actor</h2>
 * <p>{@code actor}: {@code HUMAN} (user token), {@code AGENT} (client token: MCP
 * server, Application, job identity), {@code DEVICE} (signed device) — always derived from the verified
 * TOKEN, never from a header that the caller would set.</p>
 *
 * <h2>What is not logged</h2>
 * <p>Anonymous requests (public routes {@code POST /devices}, {@code POST /tickets}): their
 * tenant is just a header that anyone can set, writing them would let an anonymous user fill the
 * log of any tenant. The 401s of the security chain do not get this far.
 * {@code POST /client-errors} (2026-10-23): console telemetry, not an action on a
 * resource; each report already has its log line, its counter ({@code graal.client.errors}) and
 * its rate cap — auditing it would add up to 30 rows per minute and per replica without saying
 * anything about who did what.</p>
 */
@Slf4j
@Component
public class AuditActionWebFilter implements WebFilter, Ordered {

    public static final int ORDER = 0;

    static final String PREFIX = ContractOperations.PREFIX + "/";
    static final Set<HttpMethod> WRITES = Set.of(HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE);

    /** Console telemetry, outside the audit log (see the class Javadoc). */
    static final String CLIENT_ERRORS = PREFIX + "client-errors";

    /** Status written when the client disconnects before the response (NGINX convention). */
    static final int CLIENT_CLOSED_REQUEST = 499;

    private static final Pattern IP_LITERAL = Pattern.compile("^[0-9A-Fa-f:.]{2,45}$");
    private static final int MAX_PEEK_BYTES = 64 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    static final Set<HttpMethod> READS = Set.of(HttpMethod.GET, HttpMethod.HEAD);
    /** Retries of an insert that hits a transient error, before declaring the row lost. */
    static final int RETRIES = 3;

    private final ObjectProvider<AuditActionManagerInputPort> auditActions;
    private final InstantFactory instantFactory;
    private final AuditRoutes routes;
    private final boolean trustRealIp;
    private final boolean journalReads;

    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicLong recorded = new AtomicLong();
    private final AtomicLong lost = new AtomicLong();
    private final Counter recordedCounter;
    private final Counter lostCounter;

    public AuditActionWebFilter(ObjectProvider<AuditActionManagerInputPort> auditActions,
                                InstantFactory instantFactory,
                                ObjectProvider<MeterRegistry> meterRegistry,
                                @Value("${graal.audit.trust-x-real-ip:true}") boolean trustRealIp,
                                @Value("${graal.audit.reads.enabled:true}") boolean journalReads) {
        this.auditActions = auditActions;
        this.instantFactory = instantFactory;
        this.routes = AuditRoutes.fromContract();
        this.trustRealIp = trustRealIp;
        this.journalReads = journalReads;
        MeterRegistry registry = meterRegistry.getIfAvailable();
        this.recordedCounter = registry == null ? null : GraalMeter.AUDIT_ACTIONS.counter(registry, "recorded");
        this.lostCounter = registry == null ? null : GraalMeter.AUDIT_ACTIONS.counter(registry, "lost");
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    /** Rows written since startup (for tests and diagnosis). */
    public long recordedCount() {
        return this.recorded.get();
    }

    /** Writes in progress (diagnosis: the R2DBC pool bounds them, no more drops). */
    public int inFlight() {
        return this.inFlight.get();
    }

    /** Rows LOST since startup: database unavailable beyond the retries. */
    public long lostCount() {
        return this.lost.get();
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        String path = request.getPath().pathWithinApplication().value();
        if (!path.startsWith(PREFIX)
                || (HttpMethod.POST.equals(request.getMethod()) && CLIENT_ERRORS.equals(path))) {
            return chain.filter(exchange);
        }
        boolean write = WRITES.contains(request.getMethod());
        boolean read = this.journalReads && READS.contains(request.getMethod());
        AuditTrail trail = new AuditTrail();
        AtomicReference<Authentication> caller = new AtomicReference<>();
        AtomicBoolean finished = new AtomicBoolean();
        CreatedIdPeek peek = HttpMethod.POST.equals(request.getMethod()) ? new CreatedIdPeek(exchange.getResponse()) : null;
        ServerWebExchange downstream = peek == null ? exchange : exchange.mutate().response(peek).build();

        // On the ORIGINAL response: it is the one the error handler writes.
        // The response WAITS for its row (F8.10): nothing leaves before it is in the database.
        exchange.getResponse().beforeCommit(() -> finish(exchange, write || read, trail, caller.get(), peek, finished, null));

        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .doOnNext(caller::set)
                .then(chain.filter(downstream))
                .doOnError(error -> {
                    if (isRefusal(error)) {
                        // Refusal outside RBAC (hand-written administrator check): the exact permission
                        // is not known, the action derived from the path replaces it.
                        trail.deny(null, null, null);
                    }
                })
                // The client is gone: no response left to hold back, the row is written without being awaited.
                .doOnCancel(() -> finish(exchange, write || read, trail, caller.get(), peek, finished, CLIENT_CLOSED_REQUEST).subscribe())
                .contextWrite(context -> context.put(AuditTrail.KEY, trail));
    }

    private static boolean isRefusal(Throwable error) {
        return error instanceof InternalException internal && internal.getError() != null
                && "UNAUTHORIZED".equals(internal.getError().getCode())
                // Refused with a code that says which refusal it is.
                || error instanceof ForbiddenException || error instanceof RefusedException
                || error instanceof org.springframework.security.access.AccessDeniedException;
    }

    private Mono<Void> finish(ServerWebExchange exchange, boolean journaled, AuditTrail trail, Authentication authentication,
                              CreatedIdPeek peek, AtomicBoolean finished, Integer forcedStatus) {
        if (!finished.compareAndSet(false, true)) {
            return Mono.empty();
        }
        try {
            ServerHttpResponse response = exchange.getResponse();
            HttpStatusCode code = response.getStatusCode();
            int status = forcedStatus != null ? forcedStatus : (code == null ? 200 : code.value());
            AuditTrail.Denial denial = trail.denial();
            if (denial == null && status == HttpStatus.FORBIDDEN.value()) {
                // A handler that answers the refusal itself: no error went through the chain.
                denial = new AuditTrail.Denial(null, null, null);
            }
            boolean denied = denial != null && status >= 400;
            if (!journaled && !denied) {
                return Mono.empty();
            }
            AuditAction action = build(exchange.getRequest(), authentication, status, denied ? denial : null,
                    peek == null ? null : peek.createdId(), RequestIdWebFilter.requestId(exchange), trail.actor(),
                    trail.externalRef());
            if (action == null) {
                return Mono.empty();
            }
            return submit(action);
        } catch (RuntimeException e) {
            // Never a failure of the request: a lost row, counted and named.
            lose(null, exchange.getRequest().getMethod().name(), exchange.getRequest().getPath().value(), e);
            return Mono.empty();
        }
    }

    /**
     * A query of the lake through the SQL endpoint (ADR 0139): its host has an authentication of its own and is served
     * before the security chain, so that this filter never sees it. The same action as a query of the console, written at
     * the same point; a read, hence under the same setting as the other reads. The reference is the engine's name for
     * the query, never its text.
     */
    public Mono<Void> lakeQuery(ServerWebExchange exchange, Authentication caller, String dataWarehouseId, String queryId) {
        return this.journalReads ? lakeLine(exchange, caller, 200, null, dataWarehouseId, queryId) : Mono.empty();
    }

    /**
     * A refusal of that endpoint, which answers it in the body of a 200: written as a refusal of the API, whether reads
     * are logged or not. The data warehouse is absent when the refusal comes before one is chosen.
     */
    public Mono<Void> lakeQueryRefused(ServerWebExchange exchange, Authentication caller, String dataWarehouseId,
                                       String queryId) {
        return lakeLine(exchange, caller, 403, new AuditTrail.Denial(null, null, null), dataWarehouseId, queryId);
    }

    private Mono<Void> lakeLine(ServerWebExchange exchange, Authentication caller, int status, AuditTrail.Denial denial,
                                String dataWarehouseId, String queryId) {
        AuditAction line = build(exchange.getRequest(), caller, status, denial, null, RequestIdWebFilter.requestId(exchange));
        return line == null ? Mono.empty() : submit(line.toBuilder()
                .action("/query/create")
                .resourceType("datawarehouse")
                .resourceId(cut(dataWarehouseId, 255))
                .kind(AuditAction.READ)
                .externalRef(cut(queryId, 256))
                .build());
    }

    AuditAction build(ServerHttpRequest request, Authentication authentication, int status,
                      AuditTrail.Denial denial, String createdId, String requestId) {
        return build(request, authentication, status, denial, createdId, requestId, null);
    }

    AuditAction build(ServerHttpRequest request, Authentication authentication, int status,
                      AuditTrail.Denial denial, String createdId, String requestId, AuditTrail.Actor verified) {
        return build(request, authentication, status, denial, createdId, requestId, verified, null);
    }

    AuditAction build(ServerHttpRequest request, Authentication authentication, int status,
                      AuditTrail.Denial denial, String createdId, String requestId, AuditTrail.Actor verified,
                      String externalRef) {
        String tenantId;
        String principalType;
        String principalId;
        String principalName;
        String azp = null;
        String actor = null;
        if (verified != null && !(authentication instanceof InternalAuthentication)) {
            // A public route that authenticates itself (ADR 0121, the SCIM server): its handler noted
            // the actor AFTER verifying the token; the security chain, for its part, left it anonymous.
            tenantId = verified.tenantId();
            principalType = verified.principalType();
            principalId = null;
            principalName = verified.principalName();
            actor = verified.actor();
        } else if (authentication instanceof InternalAuthentication internal) {
            tenantId = internal.getTenantId();
            principalType = internal.getType().name();
            principalId = AbstractRbacService.principalIdOf(internal);
            if (internal.getPrincipal() instanceof Jwt jwt) {
                azp = jwt.getClaimAsString("azp");
            }
            principalName = internal.getUser() != null && internal.getUser().getUsername() != null
                    ? internal.getUser().getUsername() : azp;
        } else if (authentication instanceof SignatureAuthenticationToken) {
            // A signed device (HMAC): its tenant was resolved by the security chain from
            // X-Tenant; its identity is the device of the route. The signature is not written.
            tenantId = request.getHeaders().getFirst("X-Tenant");
            principalType = "DEVICE";
            principalId = null;
            principalName = null;
        } else {
            return null;
        }
        if (tenantId == null || tenantId.isBlank()) {
            return null;
        }
        String path = request.getPath().pathWithinApplication().value();
        AuditRoutes.Route route = this.routes.resolve(request.getMethod(), path, request.getQueryParams());
        String resourceType = route.resourceType();
        String resourceId = route.resourceId() != null ? route.resourceId() : createdId;
        String actionName = route.action();
        if (denial != null) {
            if (denial.permission() != null) {
                actionName = denial.permission();
            }
            if (denial.resourceType() != null) {
                resourceType = denial.resourceType();
                resourceId = denial.resourceId();
            }
        }
        String projectId = route.projectId();
        if (projectId == null && "project".equals(resourceType)) {
            projectId = resourceId;
        }
        return AuditAction.builder()
                .id(UUID.randomUUID().toString())
                .tenantId(cut(tenantId, 255))
                // PostgreSQL precision (microsecond): the cursor compares what it reads back.
                .created(this.instantFactory.now().truncatedTo(ChronoUnit.MICROS))
                .principalType(principalType)
                .principalId(cut(principalId, 255))
                .principalName(cut(principalName, 255))
                .azp(cut(azp, 255))
                .projectId(cut(projectId, 255))
                .resourceType(cut(resourceType, 64))
                .resourceId(cut(resourceId, 255))
                .action(cut(actionName, 255))
                .operationId(cut(route.operationId(), 255))
                .method(request.getMethod().name())
                .path(cut(path, 2048))
                .result(denial != null ? AuditAction.DENIED : AuditAction.ALLOWED)
                .httpStatus(status)
                .requestId(cut(requestId, 255))
                .ip(clientIp(request))
                .actor(actor != null ? actor : AuditAction.actorOf(principalType))
                .kind(AuditAction.kindOf(request.getMethod().name()))
                .externalRef(cut(externalRef, 256))
                .build();
    }

    /**
     * The insert, AWAITED by the response. Transient errors are retried; beyond that, the
     * row is lost (counted, logged in full) and the response is sent anyway: the
     * returned {@code Mono} never carries an error.
     */
    private Mono<Void> submit(AuditAction action) {
        AuditActionManagerInputPort port = this.auditActions.getIfAvailable();
        if (port == null) {
            lose(action, action.method(), action.path(), new IllegalStateException("no AuditActionManagerInputPort in the context"));
            return Mono.empty();
        }
        return Mono.defer(() -> {
                    this.inFlight.incrementAndGet();
                    return port.record(action).doFinally(signal -> this.inFlight.decrementAndGet());
                })
                .retryWhen(reactor.util.retry.Retry.backoff(RETRIES, java.time.Duration.ofMillis(50))
                        .maxBackoff(java.time.Duration.ofSeconds(1)))
                .then(Mono.<Void>fromRunnable(() -> {
                    this.recorded.incrementAndGet();
                    if (this.recordedCounter != null) {
                        this.recordedCounter.increment();
                    }
                }))
                .onErrorResume(error -> {
                    lose(action, action.method(), action.path(), reactor.core.Exceptions.unwrap(error));
                    return Mono.empty();
                });
    }

    private void lose(AuditAction action, String method, String path, Throwable error) {
        this.lost.incrementAndGet();
        if (this.lostCounter != null) {
            this.lostCounter.increment();
        }
        log.error("Audit log: LOST entry ({} {} — tenant {}, principal {}/{}, action {}, status {}): {}",
                method, path,
                action == null ? null : action.tenantId(),
                action == null ? null : action.principalType(),
                action == null ? null : action.principalId(),
                action == null ? null : action.action(),
                action == null ? null : action.httpStatus(),
                error.toString());
        if (action != null) {
            // The ENTIRE row, so that a loss can be recovered from the logs (Loki): it carries
            // neither body, nor query, nor token.
            try {
                log.error("AUDIT_LOST {}", JSON.writeValueAsString(action));
            } catch (RuntimeException e) {
                log.error("AUDIT_LOST (unreadable entry: {})", e.toString());
            }
        }
    }

    private String clientIp(ServerHttpRequest request) {
        if (!this.trustRealIp) {
            return null;
        }
        // X-Real-IP, overwritten by the platform's NGINX ingress.
        // Never getRemoteAddress(): CoreBeans' ForwardedHeaderTransformer rewrites it from
        // the LEFTMOST entry of X-Forwarded-For, the one supplied by the caller.
        String value = request.getHeaders().getFirst("X-Real-IP");
        if (value == null) {
            return null;
        }
        String ip = value.trim();
        return IP_LITERAL.matcher(ip).matches() ? ip : null;
    }

    private static String cut(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    /**
     * Reads the top-level {@code id} of a successful creation response, and nothing else. The
     * buffer is not consumed ({@code toString} at a given position); beyond
     * {@value #MAX_PEEK_BYTES} bytes, or if the JSON arrives in several buffers, we give up:
     * the row will have no resource identifier, it will not be lost.
     */
    static final class CreatedIdPeek extends ServerHttpResponseDecorator {

        private volatile String createdId;
        private final AtomicBoolean looked = new AtomicBoolean();

        CreatedIdPeek(ServerHttpResponse delegate) {
            super(delegate);
        }

        String createdId() {
            return this.createdId;
        }

        @Override
        public Mono<Void> writeWith(Publisher<? extends DataBuffer> body) {
            if (body instanceof Mono<? extends DataBuffer> mono) {
                return super.writeWith(mono.doOnNext(this::peek));
            }
            return super.writeWith(Flux.from(body).doOnNext(this::peek));
        }

        private void peek(DataBuffer buffer) {
            if (!this.looked.compareAndSet(false, true)) {
                return;
            }
            HttpStatusCode status = getStatusCode();
            MediaType type = getHeaders().getContentType();
            if (status == null || !status.is2xxSuccessful() || type == null || !type.getSubtype().endsWith("json")
                    || buffer.readableByteCount() > MAX_PEEK_BYTES) {
                return;
            }
            try {
                String json = buffer.toString(buffer.readPosition(), buffer.readableByteCount(), StandardCharsets.UTF_8);
                JsonNode id = JSON.readTree(json).path("id");
                if (id.isString() && !id.asString().isBlank()) {
                    this.createdId = cut(id.asString(), 255);
                }
            } catch (RuntimeException e) {
                // Truncated JSON or another shape: no identifier, nothing else.
                log.debug("Audit log: unreadable creation id ({})", e.toString());
            }
        }
    }
}

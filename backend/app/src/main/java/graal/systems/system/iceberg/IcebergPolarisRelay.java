package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.nimbusds.jwt.JWTClaimsSet;
import graal.systems.core.InternalException;
import graal.systems.system.LakeSession;
import graal.systems.system.TenantSchemas;
import io.netty.channel.ChannelOption;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.iceberg.exceptions.BadRequestException;
import org.apache.iceberg.exceptions.ForbiddenException;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The relay of Polaris's Iceberg REST API through graal-api (ADR 0087, {@code rest} mode):
 * {@code /iceberg/<tenant>/polaris/v1/**} → {@code <polaris>/api/catalog/v1/**}.
 *
 * <p><strong>Why</strong>: a run only reaches graal-api through its Service (like the facade in {@code jdbc}
 * mode); Polaris, for its part, is only open to the {@code graal-run} namespace. The runs of an infrastructure
 * by kubeconfig (ADR 0088, another namespace) did not reach it. With the relay, the {@code catalog} block of the
 * run token designates graal-api, reachable wherever it is. Polaris will only be CLOSED to runs once
 * the 8181 entries are removed from the operator's base network policy (graal-run namespace): NetworkPolicies
 * add up. Only METADATA goes through here: the files go to the RGW with the vended credentials.</p>
 *
 * <p><strong>What goes through</strong>:</p>
 * <ul>
 *   <li>a token issued by graal-api for a RUN of THIS tenant ({@link IcebergOidcIssuer#verify},
 *       {@link IcebergOidcEndpoints#claimsOf}) — never the administration one ({@code root}), nor
 *       Trino's; Polaris checks the token again and applies its permissions;</li>
 *   <li>GET, HEAD, POST, DELETE under {@code v1/} only: neither the management API nor health;</li>
 *   <li>the RELAYED path is exactly the one that is checked ({@code pathWithinApplication}, encoded); a
 *       context prefix (set by {@code X-Forwarded-Prefix}, security review of the relay, point 1) returns
 *       404;</li>
 *   <li>no {@code .}/{@code ..} segment, nor encoded slash, dot, backslash or percent
 *       ({@code %2F}, {@code %2E}, {@code %5C}, {@code %25}), nor matrix parameter ({@code ;});</li>
 *   <li>a single {@code Authorization} value, the one that was verified; the other headers from an
 *       ALLOWlist, in both directions;</li>
 *   <li>a body of {@value #MAX_BODY} bytes at most, of declared length; a bounded connection pool and
 *       a timeout on the whole exchange: a few slow runs do not saturate the relay for the others;</li>
 *   <li><strong>one request is answered here</strong> (ADR 0113, follow-up 6): the list of the root namespaces. Polaris
 *       would ask a right on the catalog, which would show the names of every tenant; the relay names the only one the
 *       token is for;</li>
 *   <li><strong>never a purge</strong> (ADR 0117, #446): a {@code DELETE …/tables/<t>?purgeRequested=true}
 *       (pyiceberg {@code purge_table}, Spark {@code DROP TABLE … PURGE}, any {@code DROP TABLE} of a dedicated
 *       Trino)
 *       goes to Polaris as {@code purgeRequested=false}; if Polaris accepts it, graal-api queues the purge
 *       ({@link IcebergTablePurges}) and runs it itself, at a capped rate, with its own S3 client. Polaris
 *       refuses any purge anyway (catalog with {@code drop-with-purge=false}). The tenant's rule
 *       ({@value IcebergTablePurges#POLICY_KEY} = {@code admins}) refuses with 403 a purge requested by a run
 *       whose
 *       identity does not administer the tenant, BEFORE anything goes to Polaris.</li>
 *   <li><strong>the access rules of the lake</strong> (ADR 0136): while an add-on module governs the reads, a run only
 *       reaches the tables of which nothing is hidden from its identity, in the shapes of {@link LakeRelayRules}; its
 *       token is then of an audience Polaris refuses, and the relay calls Polaris with one of its own.</li>
 * </ul>
 * <p>Like the other routes of {@code /iceberg/**}, it is INTERNAL: a request that came through an ingress gets
 * 404. In service, the {@code ForwardedHeaderTransformer} removes X-Forwarded-For and Forwarded before the
 * filters: it is {@code X-Real-IP} (set by the ingress) that decides. Filter BEFORE the security chain: the
 * Polaris token is not a graal-api token, the relay is what verifies it.</p>
 */
@Slf4j
public class IcebergPolarisRelay implements WebFilter, Ordered {

    static final Pattern PATH = Pattern.compile("^/iceberg/([A-Za-z0-9_-]+)/polaris/(v1/.*)$");
    /** {@code v1/<catalog>/namespaces/<ns>/tables/<table>} (ENCODED segments): the target of a DROP. */
    static final Pattern TABLE = Pattern.compile("^v1/[^/]+/namespaces/([^/]+)/tables/([^/]+)$");
    /** The Iceberg REST parameter that requests the purge; any value case, any position in the query. */
    static final Pattern PURGE_REQUESTED = Pattern.compile("(^|&)purgeRequested=([^&]*)");
    static final Set<HttpMethod> METHODS = Set.of(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.POST, HttpMethod.DELETE);
    /** Toward Polaris: what an Iceberg REST client sends. */
    static final List<String> REQUEST_HEADERS = List.of(HttpHeaders.AUTHORIZATION, HttpHeaders.CONTENT_TYPE, HttpHeaders.ACCEPT,
            HttpHeaders.CONTENT_ENCODING, "X-Iceberg-Access-Delegation", "X-Client-Version", "X-Client-Git-Commit-Short");
    /** Toward the run: the type, the ETag (conditional loading of a table) and the encoding. */
    static final List<String> RESPONSE_HEADERS = List.of(HttpHeaders.CONTENT_TYPE, HttpHeaders.ETAG, HttpHeaders.CONTENT_ENCODING);
    private static final Pattern FORBIDDEN_RAW = Pattern.compile("(?i)%2f|%2e|%5c|%25|\\\\|;");
    /** The largest relayed body (a table commit: a few KiB in practice). */
    static final long MAX_BODY = 10L * 1024 * 1024;
    static final Duration EXCHANGE_TIMEOUT = Duration.ofMinutes(2);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final PolarisCatalog catalog;
    private final boolean enabled;
    private final WebClient client;
    /** ADR 0117: the purge queue and what is needed to judge a run's identity; {@code null} = no relayed purge. */
    private IcebergTablePurges purges;
    private RunTokenAuthenticator runTokens;
    private graal.systems.system.port.TenantManagerInputPort tenants;

    /** ADR 0136: what the rules of the lake ask before a run reaches a table. */
    private LakeFiles lakeFiles = LakeFiles.NONE;

    /** {@code enabled}: {@code graal.iceberg.polaris.run-relay}; false = 501, runs reach Polaris directly. */
    public IcebergPolarisRelay(PolarisCatalog catalog, boolean enabled) {
        this(catalog, enabled, WebClient.builder().clientConnector(new ReactorClientHttpConnector(
                HttpClient.create(ConnectionProvider.builder("graal-polaris-relay")
                                .maxConnections(64)
                                .pendingAcquireMaxCount(256)
                                .pendingAcquireTimeout(Duration.ofSeconds(10))
                                .maxIdleTime(Duration.ofSeconds(30))
                                .build())
                        .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 5_000)
                        .followRedirect(false)
                        .responseTimeout(EXCHANGE_TIMEOUT))).build());
    }

    IcebergPolarisRelay(PolarisCatalog catalog, boolean enabled, WebClient client) {
        this.catalog = catalog;
        this.enabled = enabled;
        this.client = client;
    }

    /**
     * Arms the purge processing (ADR 0117). Without it, a purge goes as is and Polaris refuses it (403,
     * {@code drop-with-purge=false}).
     */
    public IcebergPolarisRelay withPurges(IcebergTablePurges purges, RunTokenAuthenticator runTokens,
                                          graal.systems.system.port.TenantManagerInputPort tenants) {
        this.purges = purges;
        this.runTokens = runTokens;
        this.tenants = tenants;
        return this;
    }

    /** The access rules of the lake (ADR 0136), asked of every table a run reaches through here. */
    public IcebergPolarisRelay withLakeFiles(LakeFiles files, graal.systems.system.port.TenantManagerInputPort tenantRegistry) {
        this.lakeFiles = files;
        this.tenants = tenantRegistry;
        return this;
    }

    @Override
    public int getOrder() {
        return -205;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        Matcher m = PATH.matcher(path);
        if (!m.matches()) {
            return chain.filter(exchange);
        }
        HttpHeaders h = exchange.getRequest().getHeaders();
        if (h.containsHeader("X-Real-IP") || h.containsHeader("X-Forwarded-For") || h.containsHeader("Forwarded")
                || !exchange.getRequest().getPath().contextPath().value().isEmpty()) {
            return status(exchange, HttpStatus.NOT_FOUND);
        }
        if (!this.enabled || !this.catalog.enabled() || !this.catalog.settings().rest()) {
            return error(exchange, HttpStatus.NOT_IMPLEMENTED, "feature_disabled", "iceberg.polaris: relay served in rest mode only");
        }
        HttpMethod method = exchange.getRequest().getMethod();
        if (!METHODS.contains(method)) {
            return error(exchange, HttpStatus.METHOD_NOT_ALLOWED, "MethodNotAllowed", "method not relayed");
        }
        // `tail` comes from the path within the application, ENCODED: it is that, and that alone, that goes to Polaris.
        String tail = m.group(2);
        String query = exchange.getRequest().getURI().getRawQuery();
        if (!safe(tail) || FORBIDDEN_RAW.matcher(tail).find() || (query != null && query.contains("%25"))) {
            return error(exchange, HttpStatus.BAD_REQUEST, "BadRequestException", "path not relayed");
        }
        String tenantId = m.group(1);
        List<String> authorizations = h.getOrEmpty(HttpHeaders.AUTHORIZATION);
        String authorization = authorizations.size() == 1 ? authorizations.get(0) : null;
        Matcher table = HttpMethod.DELETE.equals(method) ? TABLE.matcher(tail) : null;
        boolean purge = table != null && table.matches() && purgeRequested(query) && this.purges != null;
        return runTokenOf(tenantId, authorization).flatMap(valid -> {
            if (!valid) {
                return error(exchange, HttpStatus.UNAUTHORIZED, "NotAuthorizedException", "a catalog token of a run of this tenant is required");
            }
            if (listsRootNamespaces(exchange.getRequest(), tail)) {
                return ownNamespace(exchange, tenantId);
            }
            JWTClaimsSet c = this.catalog.issuer().verifyRun(authorization.substring(7).trim(), Instant.now()).orElseThrow();
            // A relay-only token (ADR 0136) stays here: Polaris gets one of the same principal that the run never sees.
            String upstream = c.getAudience().contains(IcebergOidcIssuer.RELAY_AUDIENCE)
                    ? "Bearer " + this.catalog.issuer().forPolaris(c, Instant.now()) : authorization;
            java.util.function.Function<Flux<DataBuffer>, Mono<Void>> pass = content -> purge
                    ? purge(exchange, h, path, tail, query, upstream, tenantId, table.group(1), table.group(2))
                    : relay(exchange, method, h, path, tail, query, upstream, content, null);
            RunTokens.Claims run = IcebergOidcEndpoints.claimsOf(c, tenantId);
            // An engine asks the rules itself, table by table and column by column (ADR 0133).
            if (run == null || !this.lakeFiles.governed()) {
                return pass.apply(exchange.getRequest().getBody());
            }
            return governed(exchange, method, h, tail, tenantId, run, pass);
        });
    }

    /**
     * {@code GET v1/<catalog>/namespaces} with no parent, or an empty one. Every value of a repeated {@code parent} has to
     * be empty, so that a request that may mean a namespace stays Polaris's to judge.
     */
    private boolean listsRootNamespaces(ServerHttpRequest request, String tail) {
        return HttpMethod.GET.equals(request.getMethod()) && tail.equals("v1/" + this.catalog.settings().catalog() + "/namespaces")
                && request.getQueryParams().getOrDefault("parent", List.of()).stream().allMatch(StringUtils::isEmpty);
    }

    /**
     * The namespace of the tenant of the token and nothing else, in one page whatever {@code pageSize} says. It exists: no
     * token of a run or of an engine is issued before it was created.
     */
    private static Mono<Void> ownNamespace(ServerWebExchange exchange, String tenantId) {
        exchange.getResponse().getHeaders().setCacheControl("no-store");
        return json(exchange, HttpStatus.OK, Map.of("namespaces", List.of(List.of(TenantSchemas.of(tenantId)))));
    }

    /**
     * ADR 0136: the request of a run, relayed only once every table it reaches is open to the identity of the run, and,
     * when the answer hands over its files, recorded.
     */
    private Mono<Void> governed(ServerWebExchange exchange, HttpMethod method, HttpHeaders h, String tail, String tenantId,
                                RunTokens.Claims run, java.util.function.Function<Flux<DataBuffer>, Mono<Void>> pass) {
        String encoding = h.getFirst(HttpHeaders.CONTENT_ENCODING);
        boolean reads = LakeRelayRules.needsBody(method, tail);
        if (reads && encoding != null && !"identity".equalsIgnoreCase(encoding)) {
            return error(exchange, HttpStatus.BAD_REQUEST, "BadRequestException", "an encoded body is not relayed");
        }
        if (HttpMethod.POST.equals(method) && (h.getContentLength() < 0 || h.getContentLength() > MAX_BODY)) {
            // Answered by relay(), which reads nothing of such a body.
            return pass.apply(Flux.empty());
        }
        Mono<Optional<byte[]>> body = !reads ? Mono.just(Optional.empty())
                : DataBufferUtils.join(exchange.getRequest().getBody(), (int) MAX_BODY).map(buffer -> {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes);
                    DataBufferUtils.release(buffer);
                    return Optional.of(bytes);
                }).defaultIfEmpty(Optional.of(new byte[0]));
        LakeSession session = new LakeSession(LakeSession.Use.READ, LakeSession.Principal.CLIENT, run.clientId());
        return body.flatMap(read -> this.tenants.findTenantById(tenantId)
                        .switchIfEmpty(Mono.error(() -> new ForbiddenException("Not allowed")))
                        .flatMap(tenant -> {
                            LakeFiles.Caller caller = new LakeFiles.Caller(tenant, this.catalog.base() + TenantSchemas.of(tenant) + "/",
                                    session, run.runId());
                            List<LakeRelayRules.Asked> asked = LakeRelayRules.asked(method, tail, TenantSchemas.of(tenant), caller.root(),
                                    read.orElse(null));
                            // Every table first: a refusal of the second one leaves no record of the first.
                            return Flux.fromIterable(asked).concatMap(a -> a.creation()
                                            ? this.lakeFiles.create(caller, a.table(), false)
                                            : a.record()
                                            ? this.lakeFiles.exists(caller, a.table()).then(this.lakeFiles.check(caller, a.table()))
                                            : this.lakeFiles.check(caller, a.table()))
                                    .then(Flux.fromIterable(asked).filter(LakeRelayRules.Asked::record)
                                            .concatMap(a -> a.creation()
                                                    ? this.lakeFiles.create(caller, a.table(), true)
                                                    : this.lakeFiles.open(caller, a.table()))
                                            .then(Mono.just(read)));
                        }))
                .map(Optional::of)
                .onErrorResume(e -> refused(exchange, tail, run, e).then(Mono.just(Optional.empty())))
                .flatMap(allowed -> allowed.isEmpty() ? Mono.<Void>empty() : pass.apply(allowed.get()
                        .map(bytes -> Flux.just((DataBuffer) exchange.getResponse().bufferFactory().wrap(bytes)))
                        .orElseGet(() -> exchange.getRequest().getBody())));
    }

    /** A refusal says why; anything else means that nothing is known, and nothing is relayed. */
    private Mono<Void> refused(ServerWebExchange exchange, String tail, RunTokens.Claims run, Throwable e) {
        if (e instanceof ForbiddenException) {
            return error(exchange, HttpStatus.FORBIDDEN, "ForbiddenException", e.getMessage());
        }
        if (e instanceof org.apache.iceberg.exceptions.NoSuchTableException) {
            return error(exchange, HttpStatus.NOT_FOUND, "NoSuchTableException", e.getMessage());
        }
        if (e instanceof BadRequestException) {
            return error(exchange, HttpStatus.BAD_REQUEST, "BadRequestException", e.getMessage());
        }
        if (e instanceof InternalException refusal && !(e instanceof graal.systems.core.ServiceUnavailableException)) {
            return error(exchange, HttpStatus.FORBIDDEN, "ForbiddenException", refusal.getError().getMessage());
        }
        log.warn("Polaris relay: {} refused to run {}, the rules of the lake are not known ({})", tail, run.runId(), e.toString());
        return error(exchange, HttpStatus.SERVICE_UNAVAILABLE, "ServiceUnavailableException", "lake access unavailable");
    }

    /** {@code purgeRequested=true} (any case) among the query parameters. */
    static boolean purgeRequested(String query) {
        if (query == null) {
            return false;
        }
        Matcher m = PURGE_REQUESTED.matcher(query);
        while (m.find()) {
            if ("true".equalsIgnoreCase(m.group(2))) {
                return true;
            }
        }
        return false;
    }

    /** The same query, each {@code purgeRequested} rewritten to {@code false} (ADR 0117: Polaris never purges). */
    static String withoutPurge(String query) {
        return PURGE_REQUESTED.matcher(query).replaceAll("$1purgeRequested=false");
    }

    /**
     * A DROP with purge (ADR 0117): the tenant's rule for a run, the table read back (current location and
     * metadata) under graal-api's account, then the DROP WITHOUT purge at Polaris under the client's token (Polaris
     * judges the permission), and only if it succeeds, the purge is queued.
     */
    private Mono<Void> purge(ServerWebExchange exchange, HttpHeaders h, String path, String tail, String query, String authorization,
                             String tenantId, String nsSegment, String tableSegment) {
        String namespace = org.springframework.web.util.UriUtils.decode(nsSegment, java.nio.charset.StandardCharsets.UTF_8);
        String table = org.springframework.web.util.UriUtils.decode(tableSegment, java.nio.charset.StandardCharsets.UTF_8);
        JWTClaimsSet c = this.catalog.issuer().verify(authorization.substring(7).trim(), Instant.now()).orElse(null);
        RunTokens.Claims run = c == null ? null : IcebergOidcEndpoints.claimsOf(c, tenantId);
        Mono<Boolean> allowed;
        String requestedBy;
        if (run != null) {
            requestedBy = "run " + run.jobId() + "/" + run.runId() + " (" + run.clientId() + ")";
            allowed = this.runTokens.authenticateClaims(run)
                    .flatMap(a -> this.tenants.findTenantById(tenantId)
                            .flatMap(tenant -> this.purges.mayPurge(tenant)
                                    .contextWrite(org.springframework.security.core.context.ReactiveSecurityContextHolder.withAuthentication(a))))
                    .defaultIfEmpty(false)
                    .onErrorResume(e -> {
                        log.warn("Polaris relay: purge refused, unreadable identity of run {} ({})", run.runId(), e.toString());
                        return Mono.just(false);
                    });
        } else {
            // The engine of a dedicated warehouse: graal-api composes its DROP (`replace` output), launcher permission
            // checked.
            requestedBy = "engine " + engineOf(c);
            allowed = Mono.just(true);
        }
        String rewritten = withoutPurge(query);
        return allowed.flatMap(ok -> !ok
                ? error(exchange, HttpStatus.FORBIDDEN, "ForbiddenException", "DROP TABLE ... PURGE is reserved to the administrators of"
                        + " this tenant (" + IcebergTablePurges.POLICY_KEY + "=admins); a DROP without PURGE is allowed")
                : this.purges.locate(tenantId, namespace, table)
                        .onErrorResume(e -> {
                            log.warn("Polaris relay: table {}.{} unreadable before its purge ({}), DROP relayed without a purge", namespace, table,
                                    e.toString());
                            return Mono.just(java.util.Optional.empty());
                        })
                        .flatMap(target -> relay(exchange, HttpMethod.DELETE, h, path, tail, rewritten, authorization,
                                exchange.getRequest().getBody(), target.isEmpty() ? null : Mono.defer(() -> this.purges.enqueue(tenantId, target.get(), requestedBy))
                                        .onErrorResume(e -> {
                                            log.error("Polaris relay: {} DELETED but its purge could not be queued — "
                                                    + "orphaned files under {} ({})", target.get().display(), target.get().location(), e.toString());
                                            return Mono.empty();
                                        }).then())));
    }

    private static String engineOf(JWTClaimsSet c) {
        try {
            return c == null ? "?" : String.valueOf(c.getStringClaim("graal_engine"));
        } catch (java.text.ParseException e) {
            return "?";
        }
    }

    /** {@code afterSuccess}: run if Polaris answers 2xx, BEFORE writing the response (the purge queued). */
    private Mono<Void> relay(ServerWebExchange exchange, HttpMethod method, HttpHeaders h, String path, String tail,
                             String query, String authorization, Flux<DataBuffer> content, Mono<Void> afterSuccess) {
        if (HttpMethod.POST.equals(method) && (h.getContentLength() < 0 || h.getContentLength() > MAX_BODY)) {
            return h.getContentLength() < 0
                    ? error(exchange, HttpStatus.LENGTH_REQUIRED, "BadRequestException", "Content-Length required")
                    : error(exchange, HttpStatus.CONTENT_TOO_LARGE, "BadRequestException", "body too large");
        }
        URI target = URI.create(this.catalog.settings().catalogUri() + "/" + tail + (query == null ? "" : "?" + query));
        WebClient.RequestBodySpec spec = this.client.method(method).uri(target);
        spec.headers(out -> {
            REQUEST_HEADERS.forEach(name -> {
                List<String> values = h.get(name);
                if (values != null) {
                    out.put(name, values);
                }
            });
            out.set(HttpHeaders.AUTHORIZATION, authorization);
        });
        WebClient.RequestHeadersSpec<?> request = HttpMethod.POST.equals(method)
                ? spec.body((outputMessage, context) -> outputMessage.writeWith(content))
                : spec;
        return request.exchangeToMono(upstream -> {
                    Mono<Void> before = afterSuccess != null && upstream.statusCode().is2xxSuccessful() ? afterSuccess : Mono.empty();
                    return before.then(Mono.defer(() -> write(exchange, upstream)));
                })
                .timeout(EXCHANGE_TIMEOUT)
                .onErrorResume(e -> {
                    log.warn("Polaris relay: {} {} failed ({})", method, path, e.toString());
                    return exchange.getResponse().isCommitted() ? Mono.error(e)
                            : error(exchange, HttpStatus.SERVICE_UNAVAILABLE, "ServiceUnavailableException", "iceberg.polaris unreachable");
                });
    }

    private static Mono<Void> write(ServerWebExchange exchange, org.springframework.web.reactive.function.client.ClientResponse upstream) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(upstream.statusCode());
        HttpHeaders in = upstream.headers().asHttpHeaders();
        RESPONSE_HEADERS.forEach(name -> {
            List<String> values = in.get(name);
            if (values != null) {
                response.getHeaders().put(name, values);
            }
        });
        response.getHeaders().setCacheControl("no-store");
        return response.writeWith(upstream.bodyToFlux(DataBuffer.class));
    }

    /**
     * A valid graal-api token for a run of {@code tenantId}; or an ENGINE token whose warehouse STILL EXISTS
     * (review ADR 0113, point 5: a token issued before the warehouse was deleted does not survive the deletion).
     */
    Mono<Boolean> runTokenOf(String tenantId, String authorization) {
        IcebergOidcIssuer issuer = this.catalog.issuer();
        if (issuer == null || authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return Mono.just(false);
        }
        JWTClaimsSet c = issuer.verifyRun(authorization.substring(7).trim(), Instant.now()).orElse(null);
        if (c == null) {
            return Mono.just(false);
        }
        if (IcebergOidcEndpoints.claimsOf(c, tenantId) != null) {
            return Mono.just(true);
        }
        if (IcebergOidcEndpoints.engineClaims(c, tenantId)) {
            try {
                Long generation = c.getLongClaim("graal_gen");
                return this.catalog.engineExists(tenantId, c.getStringClaim("graal_engine"),
                        generation == null ? null : Integer.valueOf(generation.intValue()));
            } catch (java.text.ParseException e) {
                return Mono.just(false);
            }
        }
        return Mono.just(false);
    }

    /** No empty, {@code .} or {@code ..} segment, nor backslash (ENCODED path: the encoded forms are refused separately). */
    static boolean safe(String tail) {
        for (String segment : tail.split("/", -1)) {
            if (".".equals(segment) || "..".equals(segment) || segment.contains("\\")) {
                return false;
            }
        }
        return !tail.contains("//");
    }

    /** The error in Iceberg REST format ({@code {"error": {message, type, code}}}). */
    private static Mono<Void> error(ServerWebExchange exchange, HttpStatus status, String type, String message) {
        return json(exchange, status, Map.of("error", Map.of("message", message, "type", type, "code", status.value())));
    }

    private static Mono<Void> json(ServerWebExchange exchange, HttpStatus status, Object value) {
        exchange.getResponse().setStatusCode(status);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
        byte[] body = JSON.writeValueAsBytes(value);
        return exchange.getResponse().writeWith(Mono.just(exchange.getResponse().bufferFactory().wrap(body)));
    }

    private static Mono<Void> status(ServerWebExchange exchange, HttpStatus status) {
        exchange.getResponse().setStatusCode(status);
        return exchange.getResponse().setComplete();
    }
}

package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.WorkspaceHosts;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The host of the SQL endpoint (ADR 0139). Every request of that host ends here: the four paths of the protocol below,
 * and 404 for everything else, the API's own routes and the engine's web UI included. A request of another host is not
 * touched. It runs before the security chain, which knows nothing of these passwords.
 */
@Slf4j
public class SqlEndpointFilter implements WebFilter, Ordered {

    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 200;

    static final String STATEMENT = "/v1/statement";
    static final String INFO = "/v1/info";
    private static final Pattern VERSION = Pattern.compile("\\d{1,6}");

    private final SqlEndpointSettings settings;
    /** {@code null}: something the endpoint needs is missing, it does not start. */
    private final SqlEndpointGate gate;
    private final SqlEndpointRelay relay;
    /** What a client reads before it speaks: constants, and the version of the engines the platform starts. */
    private final String info;

    SqlEndpointFilter(SqlEndpointSettings settings, SqlEndpointGate gate, SqlEndpointRelay relay, String engineVersion) {
        // Read only for an endpoint that is on: a platform that does not use it starts whatever its engines are tagged.
        this.info = settings.enabled() ? info(engineVersion) : null;
        this.settings = settings;
        this.gate = gate;
        this.relay = relay;
    }

    private static String info(String engineVersion) {
        Matcher version = VERSION.matcher(engineVersion);
        if (!version.lookingAt()) {
            throw new IllegalStateException("the version of the engine does not start with a number: " + engineVersion);
        }
        return "{\"nodeVersion\":{\"version\":\"" + version.group() + "\"},\"environment\":\"graal\",\"coordinator\":true,"
                + "\"starting\":false,\"uptime\":\"1.00h\"}";
    }

    /** Whether the protocol is served: the setting is on and nothing the endpoint needs is missing. */
    boolean serving() {
        return this.relay != null;
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String host = WorkspaceHosts.rawHost(exchange.getRequest().getHeaders().getFirst(HttpHeaders.HOST));
        if (!this.settings.enabled() || host == null || !this.settings.hostName().equalsIgnoreCase(host)) {
            return chain.filter(exchange);
        }
        ServerHttpRequest request = exchange.getRequest();
        ServerHttpResponse response = exchange.getResponse();
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
        if (this.gate == null) {
            // Not a 503: a driver retries it for minutes, and never shows the text.
            return text(exchange, HttpStatus.NOT_IMPLEMENTED, "the SQL endpoint is not started: the log of graal-api says what it needs");
        }
        // Before anything is read: a password in clear is refused, not looked at.
        String forwarded = request.getHeaders().getFirst("X-Forwarded-Proto");
        if (!"https".equalsIgnoreCase(request.getURI().getScheme()) || (forwarded != null && !"https".equalsIgnoreCase(forwarded))) {
            return text(exchange, HttpStatus.FORBIDDEN, "TLS is required: connect over https");
        }
        // The path as it was sent: nothing is decoded before it is matched, and what is matched is what is relayed.
        String path = request.getURI().getRawPath();
        if (request.getURI().getRawQuery() != null) {
            return notFound(exchange);
        }
        HttpMethod method = request.getMethod();
        if (INFO.equals(path) && HttpMethod.GET.equals(method)) {
            return text(exchange, HttpStatus.OK, this.info, MediaType.APPLICATION_JSON);
        }
        if (STATEMENT.equals(path) && HttpMethod.POST.equals(method)) {
            return authenticated(exchange, caller -> DataBufferUtils.join(request.getBody(), BiSqlClassifier.MAX_LENGTH * 4)
                    .map(SqlEndpointFilter::string)
                    .defaultIfEmpty("")
                    .flatMap(sql -> this.relay.statement(exchange, caller, sql))
                    .onErrorResume(DataBufferLimitException.class, e -> text(exchange, HttpStatus.CONTENT_TOO_LARGE, "statement too long")));
        }
        Matcher page = EngineResultRewriter.PAGE.matcher(path);
        if (page.matches() && (HttpMethod.GET.equals(method) || HttpMethod.DELETE.equals(method))) {
            return authenticated(exchange, caller -> this.relay.page(exchange, caller, page.group(1), path));
        }
        return notFound(exchange);
    }

    private Mono<Void> authenticated(ServerWebExchange exchange,
                                     java.util.function.Function<graal.systems.system.adapter.SqlEndpointAuthenticator.Caller, Mono<Void>> then) {
        return this.gate.authenticate(exchange.getRequest().getHeaders())
                .map(java.util.Optional::of)
                .defaultIfEmpty(java.util.Optional.empty())
                .flatMap(caller -> {
                    if (caller.isEmpty()) {
                        // The same answer whatever is wrong with the password.
                        exchange.getResponse().getHeaders().set(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"graal\"");
                        return text(exchange, HttpStatus.UNAUTHORIZED, "authentication failed");
                    }
                    return then.apply(caller.get());
                })
                .onErrorResume(SqlEndpointGate.TooMany.class, e -> {
                    exchange.getResponse().getHeaders().set(HttpHeaders.RETRY_AFTER, "60");
                    return text(exchange, HttpStatus.TOO_MANY_REQUESTS, "too many refused passwords: retry in a minute");
                })
                // Nothing of this host falls to the error handling of the API, whose answers name other things.
                .onErrorResume(e -> !exchange.getResponse().isCommitted(), e -> {
                    log.warn("SQL endpoint: a request failed: {}", e.toString());
                    return text(exchange, HttpStatus.INTERNAL_SERVER_ERROR, "the request failed");
                });
    }

    /** One answer for whatever is not there, or not the caller's. */
    static Mono<Void> notFound(ServerWebExchange exchange) {
        return text(exchange, HttpStatus.NOT_FOUND, "not found");
    }

    private static Mono<Void> text(ServerWebExchange exchange, HttpStatus status, String body) {
        return text(exchange, status, body, MediaType.TEXT_PLAIN);
    }

    private static Mono<Void> text(ServerWebExchange exchange, HttpStatus status, String body, MediaType type) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(status);
        response.getHeaders().setContentType(type);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8))));
    }

    private static String string(DataBuffer buffer) {
        String text = buffer.toString(StandardCharsets.UTF_8);
        DataBufferUtils.release(buffer);
        return text;
    }
}

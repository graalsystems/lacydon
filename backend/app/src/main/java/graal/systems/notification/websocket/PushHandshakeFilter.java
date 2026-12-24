package graal.systems.notification.websocket;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.rest.TenantUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;

/**
 * The handshake of the notification websocket ({@value #PATH}) carries its token in
 * {@code Sec-WebSocket-Protocol}, NEVER in the URL (debt 16, 2026-10-03).
 *
 * <p>A browser cannot set any header on a {@code new WebSocket(url, protocols)}: neither
 * {@code Authorization}, nor {@code X-Tenant}. The security chain ({@code anyExchange().authenticated()})
 * therefore refused EVERY handshake coming from a browser, and the old token in {@code ?token=}
 * was only read after it — dead code, and which would have written the token into the ingress
 * access log the day the route was published. The client offers:</p>
 * <pre>new WebSocket("wss://app.&lt;domain&gt;/push?tenant=&lt;tenant&gt;", ["graal.push.v1", "graal.bearer." + token])</pre>
 *
 * <p>This filter (order {@value #ORDER}, before the chain at -100) copies the token into
 * {@code Authorization} and the request's tenant into {@code X-Tenant} (overwritten, as for
 * MLflow), then REMOVES the token entry from {@code Sec-WebSocket-Protocol}: the server only returns
 * {@value #PROTOCOL} ({@link InternalWebSocketHandler#getSubProtocols()}), never the token. The
 * rest is ordinary authentication: the tenant's realm, a token of another realm refused (401).</p>
 *
 * <p>Refused with 400: a token in the URL ({@code ?token=}), two tokens offered, a token offered
 * in addition to an {@code Authorization}. A non-browser client can still set
 * {@code Authorization} and {@code X-Tenant} itself.</p>
 */
public class PushHandshakeFilter implements WebFilter, Ordered {

    public static final String PATH = "/push";
    public static final String PROTOCOL = "graal.push.v1";
    public static final String BEARER_PREFIX = "graal.bearer.";
    static final String SEC_WEBSOCKET_PROTOCOL = "Sec-WebSocket-Protocol";
    static final int ORDER = -200;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        if (!PATH.equals(request.getPath().pathWithinApplication().value())) {
            return chain.filter(exchange);
        }
        if (request.getQueryParams().containsKey("token")) {
            return refuse(exchange);
        }
        List<String> kept = new ArrayList<>();
        List<String> bearers = new ArrayList<>();
        for (String value : request.getHeaders().getValuesAsList(SEC_WEBSOCKET_PROTOCOL)) {
            String protocol = value.trim();
            if (protocol.startsWith(BEARER_PREFIX)) {
                bearers.add(protocol.substring(BEARER_PREFIX.length()));
            } else if (!protocol.isEmpty()) {
                kept.add(protocol);
            }
        }
        boolean hasAuthorization = request.getHeaders().containsHeader(HttpHeaders.AUTHORIZATION);
        if (bearers.size() > 1 || (bearers.size() == 1 && (hasAuthorization || bearers.getFirst().isBlank()))) {
            return refuse(exchange);
        }
        String tenant = request.getQueryParams().getFirst("tenant");
        ServerHttpRequest mutated = request.mutate()
                .headers(h -> {
                    h.remove(SEC_WEBSOCKET_PROTOCOL);
                    if (!kept.isEmpty()) {
                        h.set(SEC_WEBSOCKET_PROTOCOL, String.join(", ", kept));
                    }
                    if (!bearers.isEmpty()) {
                        h.set(HttpHeaders.AUTHORIZATION, "Bearer " + bearers.getFirst());
                    }
                    if (StringUtils.isNotBlank(tenant)) {
                        h.set(TenantUtils.X_TENANT_ID, tenant);
                    }
                })
                .build();
        return chain.filter(exchange.mutate().request(mutated).build());
    }

    private static Mono<Void> refuse(ServerWebExchange exchange) {
        exchange.getResponse().setStatusCode(HttpStatus.BAD_REQUEST);
        return exchange.getResponse().setComplete();
    }

    @Override
    public int getOrder() {
        return ORDER;
    }
}

package graal.systems.app.telemetry;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.handler.TracingObservationHandler;
import org.springframework.core.Ordered;
import org.springframework.http.server.reactive.observation.ServerRequestObservationContext;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * The identifier of a request, ONE for all its traces: the {@value #HEADER} response header, the
 * {@code traceId} of the body of a 500/503/504 error, the {@code request_id} column of the audit log and the
 * Netty access log carry the same value.
 *
 * <p>It is the OpenTelemetry {@code traceId} of the request (32 hexadecimal characters): it designates the trace
 * in Tempo and, in structured logs, the line of each event (MDC {@code traceId}, set by
 * Micrometer Tracing). Without an active trace, Reactor Netty's request identifier replaces it. The
 * {@code X-Request-ID} header supplied by the caller is NEVER taken over: anyone can set it (a caller
 * could give its audit rows the identifier of another request).</p>
 *
 * <p>Order {@value #ORDER}: before the security chain (-100), so that a 401 or a 403 of the chain also carries
 * the header. The observation of the request already exists: {@code HttpWebHandlerAdapter} starts
 * it before any filter. The header is set at the {@code beforeCommit} of the response, whoever
 * writes it (router, error handler, security entry point).</p>
 */
@Component
public class RequestIdWebFilter implements WebFilter, Ordered {

    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 100;
    public static final String HEADER = "X-Request-Id";
    public static final String ATTRIBUTE = RequestIdWebFilter.class.getName() + ".requestId";

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String id = requestId(exchange);
        exchange.getAttributes().put(ATTRIBUTE, id);
        exchange.getResponse().beforeCommit(() -> Mono.fromRunnable(() -> exchange.getResponse().getHeaders().set(HEADER, id)));
        return chain.filter(exchange);
    }

    /**
     * The identifier of the request: the one this filter set, otherwise the {@code traceId} of its observation,
     * otherwise Reactor Netty's identifier. Never {@code null}.
     */
    public static String requestId(ServerWebExchange exchange) {
        if (exchange.getAttribute(ATTRIBUTE) instanceof String known) {
            return known;
        }
        String traceId = traceId(exchange);
        return traceId != null ? traceId : exchange.getRequest().getId();
    }

    /** The {@code traceId} of the HTTP observation of the request, or {@code null} without an active trace. */
    static String traceId(ServerWebExchange exchange) {
        return ServerRequestObservationContext.findCurrent(exchange.getAttributes())
                .map(context -> context.<TracingObservationHandler.TracingContext>get(TracingObservationHandler.TracingContext.class))
                .map(TracingObservationHandler.TracingContext::getSpan)
                .map(Span::context)
                .map(TraceContext::traceId)
                .filter(RequestIdWebFilter::isTraceId)
                .orElse(null);
    }

    /** A W3C traceId: non-empty, not a string of zeros (the no-op tracer returns an empty string). */
    static boolean isTraceId(String value) {
        return value != null && !value.isBlank() && !value.chars().allMatch(c -> c == '0');
    }
}

package graal.systems.core.reactive;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.micrometer.observation.Observation;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.handler.TracingObservationHandler;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import reactor.core.publisher.Mono;
import reactor.util.context.ContextView;

/**
 * The W3C {@value #HEADER} header on an outgoing call made by a hand-built {@code WebClient}
 * ({@code WebClient.builder()} without Boot's {@code ObservationRegistry}, which propagates nothing): the callee
 * (the low-code engine) then logs under the {@code traceId} of the graal-api request that called it.
 *
 * <p>The trace is read from the Reactor context of the call (the observation that WebFlux puts there for the
 * incoming
 * request, or a nested observation). Without a trace — call outside a request, no-op tracer —, nothing is
 * added; an already set {@value #HEADER} is never replaced.</p>
 */
public final class TraceparentPropagation {

    public static final String HEADER = "traceparent";

    private TraceparentPropagation() {
    }

    public static ExchangeFilterFunction filter() {
        return (request, next) -> Mono.deferContextual(context -> next.exchange(withTraceparent(request, context)));
    }

    static ClientRequest withTraceparent(ClientRequest request, ContextView context) {
        if (request.headers().containsHeader(HEADER)) {
            return request;
        }
        String traceparent = traceparent(context);
        return traceparent == null ? request : ClientRequest.from(request).header(HEADER, traceparent).build();
    }

    /** {@code 00-<traceId>-<spanId>-<01|00>}, or {@code null} without a trace in the context. */
    static String traceparent(ContextView context) {
        if (!(context.getOrDefault(ObservationThreadLocalAccessor.KEY, null) instanceof Observation observation)) {
            return null;
        }
        TracingObservationHandler.TracingContext tracing = observation.getContextView().get(TracingObservationHandler.TracingContext.class);
        Span span = tracing == null ? null : tracing.getSpan();
        TraceContext trace = span == null ? null : span.context();
        if (trace == null || !hex(trace.traceId(), 32) || !hex(trace.spanId(), 16)) {
            return null;
        }
        return "00-" + trace.traceId() + "-" + trace.spanId() + "-" + (Boolean.FALSE.equals(trace.sampled()) ? "00" : "01");
    }

    private static boolean hex(String value, int length) {
        return value != null && value.length() == length && value.chars().allMatch(c -> (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))
                && !value.chars().allMatch(c -> c == '0');
    }
}

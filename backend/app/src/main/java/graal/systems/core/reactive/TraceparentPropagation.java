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
 * L'en-tête W3C {@value #HEADER} sur un appel sortant fait par un {@code WebClient} construit à la main
 * ({@code WebClient.builder()} sans l'{@code ObservationRegistry} de Boot, qui ne propage rien) : l'appelé
 * (le moteur low-code) journalise alors sous le {@code traceId} de la requête de graal-api qui l'a appelé.
 *
 * <p>La trace est lue dans le contexte Reactor de l'appel (l'observation que WebFlux y pose pour la requête
 * entrante, ou une observation imbriquée). Sans trace — appel hors requête, traceur sans effet —, rien n'est
 * ajouté ; un {@value #HEADER} déjà posé n'est jamais remplacé.</p>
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

    /** {@code 00-<traceId>-<spanId>-<01|00>}, ou {@code null} sans trace dans le contexte. */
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

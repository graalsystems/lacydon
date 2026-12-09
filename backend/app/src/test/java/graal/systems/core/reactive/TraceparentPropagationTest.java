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
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.handler.TracingObservationHandler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.web.reactive.function.client.ClientRequest;
import reactor.util.context.Context;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** traceparent sur les appels sortants vers le moteur low-code. */
class TraceparentPropagationTest {

    private static Observation traced(String traceId, String spanId, Boolean sampled) {
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(context -> true);
        Observation observation = Observation.start("requete", registry);
        TraceContext trace = mock(TraceContext.class);
        when(trace.traceId()).thenReturn(traceId);
        when(trace.spanId()).thenReturn(spanId);
        when(trace.sampled()).thenReturn(sampled);
        Span span = mock(Span.class);
        when(span.context()).thenReturn(trace);
        TracingObservationHandler.TracingContext tracing = new TracingObservationHandler.TracingContext();
        tracing.setSpan(span);
        observation.getContext().put(TracingObservationHandler.TracingContext.class, tracing);
        return observation;
    }

    private static ClientRequest request() {
        return ClientRequest.create(HttpMethod.POST, URI.create("http://lowcode:8000/tasks/actions")).build();
    }

    @Test
    @DisplayName("trace active : 00-<traceId>-<spanId>-01 ; non échantillonnée : -00")
    void activeTrace() {
        Context context = Context.of(ObservationThreadLocalAccessor.KEY, traced("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", true));
        assertThat(TraceparentPropagation.withTraceparent(request(), context).headers().getFirst("traceparent"))
                .isEqualTo("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
        Context unsampled = Context.of(ObservationThreadLocalAccessor.KEY, traced("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", false));
        assertThat(TraceparentPropagation.withTraceparent(request(), unsampled).headers().getFirst("traceparent")).endsWith("-00");
    }

    @Test
    @DisplayName("sans trace, traceur sans effet ou en-tête déjà posé : rien n'est ajouté ni remplacé")
    void nothingToPropagate() {
        assertThat(TraceparentPropagation.withTraceparent(request(), Context.empty()).headers().containsHeader("traceparent")).isFalse();
        Context noop = Context.of(ObservationThreadLocalAccessor.KEY, traced("", "", null));
        assertThat(TraceparentPropagation.withTraceparent(request(), noop).headers().containsHeader("traceparent")).isFalse();
        ClientRequest already = ClientRequest.from(request()).header("traceparent", "00-aaaabbbbccccddddeeeeffff00001111-1111222233334444-01").build();
        Context context = Context.of(ObservationThreadLocalAccessor.KEY, traced("4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7", true));
        assertThat(TraceparentPropagation.withTraceparent(already, context).headers().getFirst("traceparent"))
                .isEqualTo("00-aaaabbbbccccddddeeeeffff00001111-1111222233334444-01");
    }
}

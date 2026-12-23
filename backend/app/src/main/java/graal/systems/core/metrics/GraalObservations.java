package graal.systems.core.metrics;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.micrometer.common.KeyValue;
import io.micrometer.common.KeyValues;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import reactor.core.publisher.Mono;

import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The BUSINESS spans of graal-api (F9.8, ADR 0053): run launch, run event, submission to
 * Kubernetes, workflow tick, sending an alert, LLM request.
 *
 * <h2>Two kinds of attributes</h2>
 * <ul>
 *   <li><strong>low cardinality</strong> ({@code lowCardinalityKeyValue}): job type, outcome,
 *       channel… — the same bounded values as the {@link GraalMeter} metrics;</li>
 *   <li><strong>high cardinality</strong> ({@code highCardinalityKeyValue}): {@code run.id},
 *       {@code tenant.id}… — SPAN attributes only, never of a metric.</li>
 * </ul>
 *
 * <h2>No duplicate counter</h2>
 * <p>Boot turns each observation into a timer. The names here all start with
 * {@value #PREFIX} and {@code management.metrics.enable.graal.trace=false} (application.yml) refuses those
 * timers: the metrics are those of the {@link GraalMeter} catalog, the spans go to traces.</p>
 */
public final class GraalObservations {

    /** The prefix of all business observations; their timers are turned off by configuration. */
    public static final String PREFIX = "graal.trace";

    public static final String RUN_LAUNCH = PREFIX + ".run.launch";
    public static final String RUN_EVENT = PREFIX + ".run.event";
    public static final String K8S_RUN_SUBMIT = PREFIX + ".k8s.run.submit";
    public static final String WORKFLOW_TICK = PREFIX + ".workflow.tick";
    public static final String NOTIFICATION_SEND = PREFIX + ".notification.send";
    public static final String LLM_REQUEST = PREFIX + ".llm.request";

    /** High-cardinality span attributes. */
    public static final String RUN_ID = "graal.run.id";
    public static final String JOB_ID = "graal.job.id";
    public static final String TENANT_ID = "graal.tenant.id";
    public static final String PROJECT_ID = "graal.project.id";

    private GraalObservations() {
    }

    /**
     * Observes {@code source}: the observation starts on subscription, child of that of the Reactor context
     * (the HTTP request, typically), and replaces it in the context of {@code source} — nested
     * spans and the {@code TRACEPARENT} of a run attach to it. {@code onValue} completes the attributes
     * once the value is known (id of the created run…); {@code beforeStop}, at the end whatever it
     * is (job type, outcome).
     */
    public static <T> Mono<T> observe(ObservationRegistry registry, String name, String contextualName,
                                      KeyValues low, KeyValues high, BiConsumer<Observation, T> onValue,
                                      Consumer<Observation> beforeStop, Supplier<Mono<T>> source) {
        if (registry == null || registry.isNoop()) {
            return Mono.defer(source);
        }
        return Mono.deferContextual(context -> {
            Observation parent = context.getOrDefault(ObservationThreadLocalAccessor.KEY, null);
            Observation observation = Observation.createNotStarted(name, registry)
                    .contextualName(contextualName)
                    .lowCardinalityKeyValues(low == null ? KeyValues.empty() : low)
                    .highCardinalityKeyValues(high == null ? KeyValues.empty() : high);
            if (parent != null) {
                observation.parentObservation(parent);
            }
            observation.start();
            return Mono.defer(source)
                    .doOnNext(value -> {
                        if (onValue != null) {
                            onValue.accept(observation, value);
                        }
                    })
                    .doOnError(observation::error)
                    .doFinally(signal -> {
                        if (beforeStop != null) {
                            beforeStop.accept(observation);
                        }
                        observation.stop();
                    })
                    .contextWrite(c -> c.put(ObservationThreadLocalAccessor.KEY, observation));
        });
    }

    /** An observed synchronous action (sending an alert); the exception is recorded then rethrown. */
    public static void observe(ObservationRegistry registry, String name, String contextualName, KeyValues low,
                               KeyValues high, Runnable action) {
        if (registry == null || registry.isNoop()) {
            action.run();
            return;
        }
        Observation.createNotStarted(name, registry)
                .contextualName(contextualName)
                .lowCardinalityKeyValues(low == null ? KeyValues.empty() : low)
                .highCardinalityKeyValues(high == null ? KeyValues.empty() : high)
                .observe(action);
    }

    /** An attribute value that is never null (Micrometer refuses {@code null}). */
    public static KeyValue kv(String key, String value) {
        return KeyValue.of(key, value == null || value.isBlank() ? GraalMeter.UNKNOWN : value);
    }
}

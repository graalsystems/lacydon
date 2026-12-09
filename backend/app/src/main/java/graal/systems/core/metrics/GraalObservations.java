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
 * Les spans MÉTIER de graal-api (F9.8, ADR 0053) : lancement d'un run, événement de run, soumission à
 * Kubernetes, tic des workflows, envoi d'une alerte, requête LLM.
 *
 * <h2>Deux sortes d'attributs</h2>
 * <ul>
 *   <li><strong>faible cardinalité</strong> ({@code lowCardinalityKeyValue}) : type de job, issue,
 *       canal… — les mêmes valeurs bornées que les métriques {@link GraalMeter} ;</li>
 *   <li><strong>forte cardinalité</strong> ({@code highCardinalityKeyValue}) : {@code run.id},
 *       {@code tenant.id}… — attributs du SPAN seulement, jamais d'une métrique.</li>
 * </ul>
 *
 * <h2>Aucun compteur en double</h2>
 * <p>Boot transforme chaque observation en minuteur. Les noms d'ici commencent tous par
 * {@value #PREFIX} et {@code management.metrics.enable.graal.trace=false} (application.yml) refuse ces
 * minuteurs : les métriques sont celles du catalogue {@link GraalMeter}, les spans vont aux traces.</p>
 */
public final class GraalObservations {

    /** Le préfixe de toutes les observations métier ; leurs minuteurs sont coupés par configuration. */
    public static final String PREFIX = "graal.trace";

    public static final String RUN_LAUNCH = PREFIX + ".run.launch";
    public static final String RUN_EVENT = PREFIX + ".run.event";
    public static final String K8S_RUN_SUBMIT = PREFIX + ".k8s.run.submit";
    public static final String WORKFLOW_TICK = PREFIX + ".workflow.tick";
    public static final String NOTIFICATION_SEND = PREFIX + ".notification.send";
    public static final String LLM_REQUEST = PREFIX + ".llm.request";

    /** Attributs de span à forte cardinalité. */
    public static final String RUN_ID = "graal.run.id";
    public static final String JOB_ID = "graal.job.id";
    public static final String TENANT_ID = "graal.tenant.id";
    public static final String PROJECT_ID = "graal.project.id";

    private GraalObservations() {
    }

    /**
     * Observe {@code source} : l'observation démarre à l'abonnement, enfant de celle du contexte Reactor
     * (la requête HTTP, typiquement), et la remplace dans le contexte de {@code source} — les spans
     * imbriqués et le {@code TRACEPARENT} d'un run s'y rattachent. {@code onValue} complète les attributs
     * une fois la valeur connue (identifiant du run créé…) ; {@code beforeStop}, à la fin quelle qu'elle
     * soit (type de job, issue).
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

    /** Une action synchrone observée (envoi d'une alerte) ; l'exception est notée puis relancée. */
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

    /** Une valeur d'attribut jamais nulle (Micrometer refuse {@code null}). */
    public static KeyValue kv(String key, String value) {
        return KeyValue.of(key, value == null || value.isBlank() ? GraalMeter.UNKNOWN : value);
    }
}

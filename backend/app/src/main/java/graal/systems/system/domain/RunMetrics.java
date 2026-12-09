package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import graal.systems.core.ServiceUnavailableException;
import graal.systems.core.metrics.GraalMeter;
import graal.systems.system.Job;
import graal.systems.system.Options;
import graal.systems.system.json.JsonTypeNames;
import io.micrometer.core.instrument.MeterRegistry;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

/**
 * Les métriques du cycle de vie d'un run ({@code graal.runs.*}) : lancement ({@link JobManager}), fin
 * ({@link EventManager}, et le chemin d'arrêt de {@link JobManager}). Tags bornés : le TYPE du job (le
 * discriminant du contrat, une trentaine de valeurs), l'issue ou le statut — jamais le run, le job, le
 * projet ni le locataire.
 */
public final class RunMetrics {

    public static final String SCHEDULED = "scheduled";
    public static final String REJECTED = "rejected";
    public static final String ERROR = "error";

    private final MeterRegistry registry;

    public RunMetrics(MeterRegistry registry) {
        this.registry = registry == null ? GraalMeter.noop() : registry;
    }

    /** Le type d'un job pour un tag : le discriminant de ses options, {@value GraalMeter#UNKNOWN} sans options. */
    public static String type(Job job) {
        Options options = job == null ? null : job.getOptions();
        if (options == null) {
            return GraalMeter.UNKNOWN;
        }
        try {
            // Le nom du contrat (`spark`, `database-migration`…), celui des gabarits et de la console.
            return JsonTypeNames.of(options);
        } catch (IllegalArgumentException e) {
            return GraalMeter.UNKNOWN;
        }
    }

    /**
     * L'issue d'un lancement refusé : {@value #REJECTED} pour un refus NOMMÉ (validation, droits, quota,
     * fonction coupée), {@value #ERROR} pour le reste (panne, service interne injoignable).
     */
    public static String outcomeOf(Throwable error) {
        if (error instanceof ServiceUnavailableException) {
            return ERROR;
        }
        return error instanceof InternalException || error instanceof FeatureDisabledException ? REJECTED : ERROR;
    }

    public void launched(String type, String outcome) {
        GraalMeter.RUNS_LAUNCHED.counter(this.registry, type, outcome).increment();
    }

    /**
     * Compte UNE fois l'issue d'un lancement : un run rendu = {@value #SCHEDULED}, rien = {@value #REJECTED}
     * (job introuvable ou illisible), une erreur selon {@link #outcomeOf}. Le type est lu à la fin : il
     * n'est connu qu'une fois le job lu.
     */
    public <T> Mono<T> countLaunch(Supplier<String> type, Mono<T> launch) {
        return launch
                .doOnSuccess(run -> launched(type.get(), run == null ? REJECTED : SCHEDULED))
                .doOnError(error -> launched(type.get(), outcomeOf(error)));
    }

    /**
     * Un run vient de finir (une seule fois par run : l'appelant ne le dit qu'après l'insertion de
     * l'événement de fin, ou l'arrêt effectif). {@code started} peut manquer : pas d'attente mesurée.
     */
    public void finished(String type, String status, Instant created, Instant started, Instant ended) {
        GraalMeter.RUNS_FINISHED.counter(this.registry, type, status).increment();
        if (created != null && ended != null && !ended.isBefore(created)) {
            GraalMeter.RUNS_DURATION.timer(this.registry, type, status).record(Duration.between(created, ended));
        }
        if (created != null && started != null && !started.isBefore(created)) {
            GraalMeter.RUNS_QUEUE.timer(this.registry, type, status).record(Duration.between(created, started));
        }
    }
}

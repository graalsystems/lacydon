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
 * The metrics of a run's lifecycle ({@code graal.runs.*}): launch ({@link JobManager}), end
 * ({@link EventManager}, and the stop path of {@link JobManager}). Bounded tags: the job's TYPE (the
 * contract discriminator, about thirty values), the outcome or the status — never the run, the job, the
 * project or the tenant.
 */
public final class RunMetrics {

    public static final String SCHEDULED = "scheduled";
    public static final String REJECTED = "rejected";
    public static final String ERROR = "error";

    private final MeterRegistry registry;

    public RunMetrics(MeterRegistry registry) {
        this.registry = registry == null ? GraalMeter.noop() : registry;
    }

    /** A job's type for a tag: the discriminator of its options, {@value GraalMeter#UNKNOWN} without options. */
    public static String type(Job job) {
        Options options = job == null ? null : job.getOptions();
        if (options == null) {
            return GraalMeter.UNKNOWN;
        }
        try {
            // The contract name (`spark`, `database-migration`…), that of the templates and the console.
            return JsonTypeNames.of(options);
        } catch (IllegalArgumentException e) {
            return GraalMeter.UNKNOWN;
        }
    }

    /**
     * The outcome of a refused launch: {@value #REJECTED} for an EXPLICIT refusal (validation, permissions, quota,
     * disabled feature), {@value #ERROR} for the rest (outage, unreachable internal service).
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
     * Counts the outcome of a launch ONCE: a run returned = {@value #SCHEDULED}, nothing = {@value #REJECTED}
     * (job not found or unreadable), an error according to {@link #outcomeOf}. The type is read at the end: it
     * is only known once the job has been read.
     */
    public <T> Mono<T> countLaunch(Supplier<String> type, Mono<T> launch) {
        return launch
                .doOnSuccess(run -> launched(type.get(), run == null ? REJECTED : SCHEDULED))
                .doOnError(error -> launched(type.get(), outcomeOf(error)));
    }

    /**
     * A run has just finished (only once per run: the caller only says so after inserting
     * the end event, or the effective stop). {@code started} may be missing: no wait measured.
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

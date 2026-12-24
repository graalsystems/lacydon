package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ResourceUsageSample;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

/**
 * The writing of usage readings of the {@code graal-run} pods (ADR 0053), their hourly rollup and their
 * retention (update of 2026-10-19). A reading already written for the same pod and the same step is
 * ignored: replaying a step doubles nothing. Rolling up the same hour twice REWRITES it (upsert): replaying
 * a rollup doubles nothing either.
 */
public interface ResourceUsageRepositoryAdapter {

    /** @return the number of rows actually written */
    Mono<Long> saveSamples(List<ResourceUsageSample> samples);

    /** The end (exclusive) of the last rolled-up hour, all tenants together; empty without any rollup. */
    Mono<Instant> rolledUpUntil();

    /** The instant of the first fine reading from {@code from} (inclusive); empty if there is none. */
    Mono<Instant> firstSampleSince(Instant from);

    /**
     * Rolls up the fine readings of the hour {@code [hour, hour + 1 h)}, all tenants, at each level
     * of scope read by the contract (run, workspace, endpoint, job, project, tenant). Upsert: the row
     * of an already rolled-up hour is replaced, never added to.
     *
     * @return the number of rollup rows written
     */
    Mono<Long> rollUpHour(Instant hour);

    /** Removes at most {@code limit} fine readings older than {@code before}; @return the number removed. */
    Mono<Long> purgeSamplesBefore(Instant before, int limit);

    /** Removes at most {@code limit} rollup rows of hours before {@code before}; @return the number removed. */
    Mono<Long> purgeHourlyBefore(Instant before, int limit);
}

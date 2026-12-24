package graal.systems.ai.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.InferenceSample;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;

/**
 * The logged inputs of served models (schema {@code s_ai}, table {@code inference_sample}). This is
 * the interface that serving (lot L03 of the program) feeds, through {@code POST /endpoints/{id}/samples} or
 * directly through this port.
 */
public interface DriftRepositoryAdapter {

    /** The project of the endpoint, if it exists in the tenant. */
    Mono<String> endpointProject(String tenantId, String endpointId);

    Mono<Long> saveSamples(List<InferenceSample> samples);

    /** At most {@code limit} inputs of {@code [from, to)}, the most recent first. */
    Flux<InferenceSample> findSamples(String tenantId, String endpointId, Instant from, Instant to, int limit);
}

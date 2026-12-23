package graal.systems.ai.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.DriftReport;
import graal.systems.ai.InferenceSample;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Map;

/** Drift monitoring of served models (F7.5). */
public interface DriftInputPort {

    /** Logs inputs ({@code {samples: [{features, prediction?, timestamp?}]}}), at most 1000 per call. */
    Mono<Long> addSamples(Tenant tenant, String endpointId, Map<String, Object> body);

    Flux<InferenceSample> findSamples(Tenant tenant, String endpointId, int limit);

    /** @param bins number of bins of the numeric PSI; {@code null} = 10 */
    Mono<DriftReport> drift(Tenant tenant, String endpointId, Instant referenceFrom, Instant referenceTo, Instant currentFrom,
                            Instant currentTo, Integer bins);
}

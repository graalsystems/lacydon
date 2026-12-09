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
 * Les entrées journalisées des modèles servis (schéma {@code s_ai}, table {@code inference_sample}). C'est
 * l'interface que le serving (lot L03 du programme) alimente, par {@code POST /endpoints/{id}/samples} ou
 * directement par ce port.
 */
public interface DriftRepositoryAdapter {

    /** Le projet de l'endpoint, s'il existe dans le locataire. */
    Mono<String> endpointProject(String tenantId, String endpointId);

    Mono<Long> saveSamples(List<InferenceSample> samples);

    /** Au plus {@code limit} entrées de {@code [from, to)}, les plus récentes d'abord. */
    Flux<InferenceSample> findSamples(String tenantId, String endpointId, Instant from, Instant to, int limit);
}

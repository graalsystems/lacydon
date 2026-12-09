package graal.systems.ai.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * La vérification d'un DAG par le moteur low-code ({@code POST /tasks/actions}, {@code type: verify}),
 * SOUS L'IDENTITÉ DE L'APPELANT ({@code /lowcode/execute} sur le locataire).
 */
public interface LowCodeVerifierAdapter {

    /** Le rapport du moteur ({@code valid}, {@code errors}…), tel qu'il le rend. */
    Mono<Map<String, Object>> verify(Tenant tenant, String language, Map<String, Object> dag);
}

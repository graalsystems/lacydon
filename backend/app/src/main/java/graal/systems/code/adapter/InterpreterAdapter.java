package graal.systems.code.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Blob;
import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

public interface InterpreterAdapter {

    boolean isSupported(Tenant tenant, String source, String destination);

    Mono<Boolean> isValid(String program, String source, String destination);

    Mono<Blob> translate(String program, String source, String destination);

    /**
     * Le rapport de vérification, en JSON ({@code POST /tasks/actions} type {@code verify}, 2026-10-06).
     * Par défaut, la seule validité ; l'interpréteur low-code rend celui du moteur (schéma par tâche,
     * frameworks compatibles). Un programme invalide lève comme {@link #isValid}.
     */
    default Mono<String> check(String program, String source, String destination) {
        return isValid(program, source, destination).thenReturn("{\"valid\":true}");
    }
}

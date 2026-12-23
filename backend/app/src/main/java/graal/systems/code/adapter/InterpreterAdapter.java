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
     * The verification report, as JSON ({@code POST /tasks/actions} type {@code verify}, 2026-10-06).
     * By default, validity only; the low-code interpreter returns the engine's (schema per task,
     * compatible frameworks). An invalid program throws like {@link #isValid}.
     */
    default Mono<String> check(String program, String source, String destination) {
        return isValid(program, source, destination).thenReturn("{\"valid\":true}");
    }
}

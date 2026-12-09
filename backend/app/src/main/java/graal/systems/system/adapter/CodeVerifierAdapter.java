package graal.systems.system.adapter;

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

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

public interface CodeVerifierAdapter {

    Mono<Boolean> verify(Tenant tenant, String source, String destination, String program);

    /**
     * Le code d'un DAG dans un langage du moteur low-code ({@code pandas}…) : l'archive que rend
     * {@code POST /tasks/actions} {@code type=code} (sessions, ADR 0042 §5). Par défaut : 501.
     */
    default Mono<byte[]> generate(Tenant tenant, String destination, String program) {
        return Mono.error(new graal.systems.core.FeatureDisabledException("lowcode-code"));
    }
}

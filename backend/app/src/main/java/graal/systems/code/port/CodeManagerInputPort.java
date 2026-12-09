package graal.systems.code.port;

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
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface CodeManagerInputPort {

    Mono<Blob> downloadCode(Tenant tenant, String source, String destination, Flux<Blob> data);

    Mono<Boolean> verifyCode(Tenant tenant, String source, String destination, Flux<Blob> data);

    /**
     * Le code d'un run low-code, traduit depuis la définition STOCKÉE dans son job : l'appelant
     * (l'init-container {@code low-code}) n'envoie que la référence du run, jamais la définition.
     * Seule l'identité du job peut l'obtenir.
     */
    Mono<Blob> downloadCodeForRun(Tenant tenant, String source, String destination, String jobId, String runId);
}

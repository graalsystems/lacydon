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
     * The code of a low-code run, translated from the definition STORED in its job: the caller
     * (the {@code low-code} init container) only sends the reference of the run, never the definition.
     * Only the job identity can obtain it.
     */
    Mono<Blob> downloadCodeForRun(Tenant tenant, String source, String destination, String jobId, String runId);
}

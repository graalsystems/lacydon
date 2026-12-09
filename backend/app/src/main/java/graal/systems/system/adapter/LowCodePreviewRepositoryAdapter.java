package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.LowCodePreview;
import reactor.core.publisher.Mono;

/** {@code s_system.lowcode_preview} (lot L07, F2.4). */
public interface LowCodePreviewRepositoryAdapter {

    Mono<LowCodePreview> create(Tenant tenant, LowCodePreview preview);

    Mono<LowCodePreview> update(Tenant tenant, LowCodePreview preview);

    Mono<LowCodePreview> findById(Tenant tenant, String jobId, String id);

    Mono<LowCodePreview> findByRunId(Tenant tenant, String runId);
}

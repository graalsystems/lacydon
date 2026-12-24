package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.JobRun;
import graal.systems.system.LowCodePreview;
import graal.systems.system.LowCodePreviewRequest;
import reactor.core.publisher.Mono;

import java.util.Map;

/** The per-step preview of a low-code DAG (F2.4, lot L07). */
public interface LowCodePreviewManagerInputPort {

    /** Starts the preview run; read the job, then {@code /run/create} on the job or the project. */
    Mono<LowCodePreview> createPreview(Tenant tenant, String jobId, Mono<LowCodePreviewRequest> body);

    Mono<LowCodePreview> findPreview(Tenant tenant, String jobId, String previewId);

    /** The end of the preview run (platform): {@code artifact} is the {@code GRAAL_PREVIEW} line, or {@code null}. */
    Mono<Void> completePreview(Tenant tenant, JobRun run, String eventType, Map<String, Object> artifact);
}

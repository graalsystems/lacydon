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

/** L'aperçu par étape d'un DAG low-code (F2.4, lot L07). */
public interface LowCodePreviewManagerInputPort {

    /** Lance le run d'aperçu ; lire le job, puis {@code /run/create} sur le job ou le projet. */
    Mono<LowCodePreview> createPreview(Tenant tenant, String jobId, Mono<LowCodePreviewRequest> body);

    Mono<LowCodePreview> findPreview(Tenant tenant, String jobId, String previewId);

    /** La fin du run d'aperçu (plateforme) : {@code artifact} est la ligne {@code GRAAL_PREVIEW}, ou {@code null}. */
    Mono<Void> completePreview(Tenant tenant, JobRun run, String eventType, Map<String, Object> artifact);
}

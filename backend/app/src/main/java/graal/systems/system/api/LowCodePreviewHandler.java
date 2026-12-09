package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.LowCodePreviewRequest;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.LowCodePreviewManagerInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import static graal.systems.system.api.Constants.DATA_ERROR;
import static graal.systems.system.api.Constants.DATA_PREVIEW;

/** {@code /jobs/{job_id}/previews} (F2.4, lot L07). */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class LowCodePreviewHandler {

    private final LowCodePreviewManagerInputPort previews;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;

    public Mono<ServerResponse> createPreview(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.previews.createPreview(tenant, jobId, request.bodyToMono(LowCodePreviewRequest.class)))
                .flatMap(p -> ServerResponse.accepted().location(request.uriBuilder().pathSegment(p.getId()).build())
                        .contentType(DATA_PREVIEW).bodyValue(p))
                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND).contentType(DATA_ERROR)
                        .bodyValue(StandardErrorCodes.JOB_NOT_FOUND.getError(jobId)));
    }

    public Mono<ServerResponse> findPreview(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        String previewId = request.pathVariable("preview_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.previews.findPreview(tenant, jobId, previewId))
                .flatMap(p -> ServerResponse.ok().contentType(DATA_PREVIEW).bodyValue(p))
                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND).contentType(DATA_ERROR)
                        .bodyValue(StandardErrorCodes.PREVIEW_NOT_FOUND.getError(previewId)));
    }
}

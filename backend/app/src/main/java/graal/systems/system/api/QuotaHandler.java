package graal.systems.system.api;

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

import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.QuotaManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.Map;

import static graal.systems.system.api.Constants.DATA_ERROR;
import static graal.systems.system.api.Constants.DATA_QUOTA;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class QuotaHandler {

    private final QuotaManagerInputPort quotaManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;

    public Mono<ServerResponse> findQuotaById(ServerRequest request) {
        String quotaId = request.pathVariable("quota_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.quotaManagerInputPort.findQuotaByIdForTenantOrSkuOrDefault(tenant, quotaId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(DATA_QUOTA)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.QUOTA_NOT_FOUND.getError(quotaId))
                                ));
    }

    /** D6 : {@code GET /tenants/{tenantId}/quotas} — les quotas effectifs d'un locataire (plateforme seule). */
    public Mono<ServerResponse> findTenantQuotas(ServerRequest request) {
        return this.quotaManagerInputPort.findQuotasOfTenant(request.pathVariable("tenant_id"))
                .flatMap(quotas -> ServerResponse.ok().contentType(DATA_QUOTA).bodyValue(quotas));
    }

    /**
     * D6 : {@code PUT /tenants/{tenantId}/quotas/{key}}, corps {@code {"limit": n}} — la limite de portée {@code tenant}.
     * Le corps est passé NON LU : le gestionnaire ne le lit qu'après le contrôle de droit.
     */
    @SuppressWarnings("unchecked")
    public Mono<ServerResponse> setTenantQuota(ServerRequest request) {
        Mono<Object> limit = request.bodyToMono(Map.class)
                .onErrorMap(e -> !(e instanceof graal.systems.core.InternalException),
                        e -> StandardErrorCodes.QUOTA_INVALID.wrapAsException("the body is not a JSON object with a limit"))
                .flatMap(body -> Mono.justOrEmpty(((Map<String, Object>) body).get("limit")));
        return this.quotaManagerInputPort.setTenantQuota(request.pathVariable("tenant_id"), request.pathVariable("key"), limit)
                .flatMap(quota -> ServerResponse.ok().contentType(DATA_QUOTA).bodyValue(quota));
    }

    /** D6 : {@code DELETE /tenants/{tenantId}/quotas/{key}} — retour au défaut ; 204, ou 404 si rien n'était posé. */
    public Mono<ServerResponse> deleteTenantQuota(ServerRequest request) {
        return this.quotaManagerInputPort.deleteTenantQuota(request.pathVariable("tenant_id"), request.pathVariable("key"))
                .then(ServerResponse.noContent().build());
    }

    public Mono<ServerResponse> findQuotas(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.quotaManagerInputPort.findQuotasForTenantOrSkuOrDefault(tenant)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(DATA_QUOTA)
                                        .bodyValue(m)));
    }
}

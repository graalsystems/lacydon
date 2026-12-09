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

import graal.systems.system.ResourceHistory;
import graal.systems.system.SearchHistory;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.HistoryManagerInputPort;
import graal.systems.core.SharedErrorCodes;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class HistoryHandler {

    private final HistoryManagerInputPort historyManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;

    public Mono<ServerResponse> getSearchHistory(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.historyManagerInputPort.findSearchHistoryForUser(tenant)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_SEARCH_HISTORY)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> getResourceHistory(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.historyManagerInputPort.findResourceHistoryForUser(tenant)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_RESULT)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> addResourceHistoryForUser(ServerRequest request) {
        String id = request.queryParam("id").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("id"));
        String type = request.queryParam("type").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("type"));

        ResourceHistory history = new ResourceHistory();
        history.setResourceId(id);
        history.setResourceType(type);

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        // Mono<Void> : `then`, pas `flatMap` — un Mono<Void> n'émet rien, le flatMap (et son
                        // corps « Result » qui n'aurait rien eu à porter) ne s'exécutait jamais : le handler
                        // rendait un Mono vide, 200 sans corps par accident (2026-10-25). Contrat : 200, sans corps.
                        this.historyManagerInputPort.addResourceHistoryForUser(tenant, history)
                                .then(ServerResponse.ok().build()));
    }

    public Mono<ServerResponse> addSearchHistoryForUser(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(SearchHistory.class)
                                .flatMap(history ->
                                        this.historyManagerInputPort.addSearchHistoryForUser(tenant, history)
                                                .collectList()
                                                .flatMap(m -> ServerResponse.ok()
                                                        .contentType(Constants.DATA_SEARCH_HISTORY)
                                                        .bodyValue(m))));
    }
}

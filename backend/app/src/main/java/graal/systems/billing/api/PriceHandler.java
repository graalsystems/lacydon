package graal.systems.billing.api;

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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.github.fge.jsonpatch.JsonPatch;
import graal.systems.billing.Price;
import graal.systems.billing.StandardErrorCodes;
import graal.systems.billing.port.PriceManagerInputPort;
import graal.systems.rest.JsonUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import static graal.systems.billing.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class PriceHandler {

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final graal.systems.security.rbac.RbacService rbacService;
    private final PriceManagerInputPort priceManagerInputPort;
    private final ObjectMapper objectMapper;

    public Mono<ServerResponse> findPriceByPriceId(ServerRequest request) {
        String priceId = request.pathVariable("price_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.priceManagerInputPort.findPriceByPriceId(tenant, priceId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_PRICE)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PRICE_NOT_FOUND.getError(priceId))
                                ));
    }

    public Mono<ServerResponse> create(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        {
                            Mono<Price> priceMono = request.bodyToMono(Price.class);
                            return priceMono
                                    .flatMap(price -> this.priceManagerInputPort.createPrice(tenant, price))
                                    .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                            .contentType(Constants.DATA_PRICE)
                                            .bodyValue(m));
                        }
                );
    }

    public Mono<ServerResponse> findPrices(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.priceManagerInputPort.findPrices(tenant)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_PRICE)
                                        .bodyValue(m))
                );
    }

    /**
     * La grille de prix est GLOBALE et s'écrit par l'administrateur de la plateforme seul : le droit
     * est vérifié AVANT de chercher le prix ou de lire le patch (pas d'oracle par la validation,
     * {@code RightBeforeValidationTest}) ; le gestionnaire le revérifie.
     */
    private Mono<Boolean> requirePlatformAdministrator() {
        return this.rbacService.isPlatformAdministrator()
                .flatMap(isAdmin -> isAdmin ? Mono.just(true) : Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()));
    }

    public Mono<ServerResponse> deletePriceById(ServerRequest request) {
        String priceId = request.pathVariable("price_id");
        return requirePlatformAdministrator().then(this.tenantWebArgumentResolver.getTenant(request))
                .flatMap(tenant ->
                        this.priceManagerInputPort.deletePriceByPriceId(tenant, priceId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PRICE_NOT_FOUND.getError(priceId))
                                )
                );
    }

    private Price applyPatchToPrice(JsonPatch patch, Price targetPrice) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetPrice, Price.class);
    }

    public Mono<ServerResponse> updatePrice(ServerRequest request) {
        String projectId = request.pathVariable("price_id");
        return requirePlatformAdministrator().then(this.tenantWebArgumentResolver.getTenant(request))
                .flatMap(tenant ->
                        this.priceManagerInputPort.findPriceByPriceId(tenant, projectId)
                                .flatMap(price ->
                                        request.bodyToMono(JsonNode.class)
                                                .map(JsonUtils::toJsonPatch)
                                                .flatMap(p ->
                                                        this.priceManagerInputPort.updatePrice(tenant, price, applyPatchToPrice(p, price))
                                                                .flatMap(e -> ServerResponse.ok()
                                                                        .contentType(Constants.DATA_PRICE)
                                                                        .bodyValue(e))))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PRICE_NOT_FOUND.getError(projectId))
                                )
                );
    }

    public Mono<ServerResponse> updateAllPrices(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.priceManagerInputPort.syncPrices()
                                .then(ServerResponse.created(request.uriBuilder().build()).build()));
    }
}

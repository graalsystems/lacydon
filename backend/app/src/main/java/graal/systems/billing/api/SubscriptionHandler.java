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
import graal.systems.rest.JsonUtils;
import graal.systems.billing.StandardErrorCodes;
import graal.systems.billing.Subscription;
import graal.systems.billing.port.SubscriptionManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class SubscriptionHandler {

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final graal.systems.security.rbac.RbacService rbacService;
    private final SubscriptionManagerInputPort subscriptionManagerInputPort;
    private final ObjectMapper objectMapper;

    public Mono<ServerResponse> findSubscriptionBySubscriptionId(ServerRequest request) {
        String subscriptionId = request.pathVariable("subscription_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.subscriptionManagerInputPort.findSubscriptionById(tenant, subscriptionId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_SUBSCRIPTION)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.SUBSCRIPTION_NOT_FOUND.getError(subscriptionId))
                                ));
    }

    public Mono<ServerResponse> create(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        {
                            Mono<Subscription> subscriptionMono = request.bodyToMono(Subscription.class);
                            return subscriptionMono
                                    .flatMap(subscription -> this.subscriptionManagerInputPort.createSubscription(tenant, subscription))
                                    .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                            .contentType(Constants.DATA_SUBSCRIPTION)
                                            .bodyValue(m));
                        }
                );
    }

    public Mono<ServerResponse> findSubscriptions(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.subscriptionManagerInputPort.findSubscriptions(tenant)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_SUBSCRIPTION)
                                        .bodyValue(m))
                );
    }

    public Mono<ServerResponse> deleteSubscriptionById(ServerRequest request) {
        String subscriptionId = request.pathVariable("subscription_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.subscriptionManagerInputPort.deleteSubscriptionById(tenant, subscriptionId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.SUBSCRIPTION_NOT_FOUND.getError(subscriptionId))
                                )
                );
    }

    /**
     * {@code PATCH /subscriptions/{id}} (2026-10-06 ; 501 par le repli du contrat avant). Comme la
     * création et la suppression : administrateur de la plateforme seul, vérifié AVANT de chercher
     * l'abonnement ou de lire le patch ({@code RightBeforeValidationTest}).
     */
    public Mono<ServerResponse> updateSubscription(ServerRequest request) {
        String subscriptionId = request.pathVariable("subscription_id");
        return this.rbacService.isPlatformAdministrator()
                .flatMap(isAdmin -> isAdmin ? this.tenantWebArgumentResolver.getTenant(request)
                        : Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()))
                .flatMap(tenant ->
                        this.subscriptionManagerInputPort.findSubscriptionById(tenant, subscriptionId)
                                .flatMap(subscription ->
                                        request.bodyToMono(JsonNode.class)
                                                .map(JsonUtils::toJsonPatch)
                                                .flatMap(p -> this.subscriptionManagerInputPort.updateSubscription(tenant, subscription,
                                                        JsonUtils.applyPatch(this.objectMapper, p, subscription, Subscription.class)))
                                                .flatMap(e -> ServerResponse.ok()
                                                        .contentType(Constants.DATA_SUBSCRIPTION)
                                                        .bodyValue(e)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.SUBSCRIPTION_NOT_FOUND.getError(subscriptionId))
                                )
                );
    }
}

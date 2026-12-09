package graal.systems.billing.api;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.port.SubscriptionUsageManagerInputPort;
import graal.systems.core.date.InstantFactory;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * {@code GET /subscription-usage} (ADR 0089, chantier 5) : vCPU souscrits, quota du namespace des runs, pic alloué sur
 * la fenêtre {@code from}/{@code to} (365 derniers jours par défaut, comme les coûts). Administrateur de la plateforme ;
 * 501 {@code feature_disabled} en {@code saas}.
 */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class SubscriptionUsageHandler {

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final SubscriptionUsageManagerInputPort subscriptionUsageManagerInputPort;
    private final InstantFactory instantFactory;

    public Mono<ServerResponse> findSubscriptionUsage(ServerRequest request) {
        Instant now = this.instantFactory.now();
        Instant from = Instants.param(request, "from").orElse(now.minus(365, ChronoUnit.DAYS));
        Instant to = Instants.param(request, "to").orElse(now);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.subscriptionUsageManagerInputPort.getSubscriptionUsage(tenant, from, to))
                .flatMap(usage -> ServerResponse.ok().contentType(Constants.DATA_SUBSCRIPTION_USAGE).bodyValue(usage));
    }
}

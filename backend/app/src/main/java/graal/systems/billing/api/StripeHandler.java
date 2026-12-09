package graal.systems.billing.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.port.PaymentProviderManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/**
 * Les trois opérations {@code /stripe/*} du contrat (ADR 0036). Le nom du chemin est celui du
 * contrat, hérité du legacy ; elles servent le fournisseur de paiement ACTIF, qui est le fournisseur
 * manuel tant que Stripe n'est pas configuré. Les deux premières sortent du repli 501.
 */
@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class StripeHandler {

    static final String STRIPE_SIGNATURE = "Stripe-Signature";

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final PaymentProviderManagerInputPort paymentProviderManagerInputPort;

    /** {@code GET /stripe/public-key} ({@code stripePublicKey}). */
    public Mono<ServerResponse> publicKey(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(this.paymentProviderManagerInputPort::configuration)
                .flatMap(configuration -> ServerResponse.ok()
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(configuration));
    }

    /**
     * {@code POST /stripe/create-setup-intent} ({@code stripeCreateSetupIntent}) : 200, comme le contrat.
     * {@code ?provider=manual} (2026-11-06) : la RUM d'un mandat SEPA déclaré, même quand Stripe est actif.
     */
    public Mono<ServerResponse> createSetupIntent(ServerRequest request) {
        String provider = request.queryParam("provider").orElse(null);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.paymentProviderManagerInputPort.createSetup(tenant, provider))
                .flatMap(setup -> ServerResponse.ok()
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(setup));
    }

    /**
     * {@code POST /stripe/webhook} ({@code stripeWebhook}) : public, appelé par Stripe. Le corps est
     * lu BRUT (la signature porte sur les octets reçus) ; 501 {@code billing.stripe} sans Stripe.
     */
    public Mono<ServerResponse> webhook(ServerRequest request) {
        String signature = request.headers().firstHeader(STRIPE_SIGNATURE);
        return request.bodyToMono(String.class)
                .defaultIfEmpty("")
                .flatMap(payload -> this.paymentProviderManagerInputPort.handleStripeEvent(payload, signature))
                .then(ServerResponse.ok().build());
    }
}

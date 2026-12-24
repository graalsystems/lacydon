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
 * The three {@code /stripe/*} operations of the contract (ADR 0036). The path name is that of the
 * contract, inherited from the legacy code; they serve the ACTIVE payment provider, which is the manual
 * provider as long as Stripe is not configured. The first two are no longer in the 501 fallback.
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
     * {@code POST /stripe/create-setup-intent} ({@code stripeCreateSetupIntent}): 200, like the contract.
     * {@code ?provider=manual} (2026-11-06): the RUM of a declared SEPA mandate, even when Stripe is active.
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
     * {@code POST /stripe/webhook} ({@code stripeWebhook}): public, called by Stripe. The body is
     * read RAW (the signature covers the bytes received); 501 {@code billing.stripe} without Stripe.
     */
    public Mono<ServerResponse> webhook(ServerRequest request) {
        String signature = request.headers().firstHeader(STRIPE_SIGNATURE);
        return request.bodyToMono(String.class)
                .defaultIfEmpty("")
                .flatMap(payload -> this.paymentProviderManagerInputPort.handleStripeEvent(payload, signature))
                .then(ServerResponse.ok().build());
    }
}

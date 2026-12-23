package graal.systems.billing.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.Invoice;
import graal.systems.billing.MandateEvidence;
import graal.systems.billing.PaymentEvent;
import graal.systems.billing.PaymentProviderConfiguration;
import graal.systems.billing.PaymentSetup;
import graal.systems.billing.Subscription;
import graal.systems.billing.Transaction;
import graal.systems.core.PaymentMethod;
import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

/**
 * The "payment provider" port (ADR 0036, lot L01 of 2026-10-10). It replaces the two ports
 * {@code RemotePaymentMethodRepositoryAdapter} and {@code RemoteTransactionRepositoryAdapter}, which
 * no longer had an adapter since the removal of Stripe (C6) and answered 501.
 *
 * <p>Two adapters: {@value #MANUAL}, always present, with no external service (SEPA mandate
 * declared and recorded, bank transfer with the invoice number as reference); {@value #STRIPE},
 * only when {@code GRAAL_STRIPE_SECRET_KEY} is set. The domain chooses
 * ({@code PaymentProviders}): a payment method stays with the provider that registered it.</p>
 */
public interface PaymentProviderAdapter {

    String MANUAL = "manual";
    String STRIPE = "stripe";

    /** {@value #MANUAL} or {@value #STRIPE}: the value written in {@code payment_method.provider}. */
    String name();

    /** What the console needs to know to offer a payment method. */
    Mono<PaymentProviderConfiguration> configuration(Tenant tenant);

    /**
     * Prepares the registration of a payment method. {@code subscription} may be null (a
     * tenant without a subscription): it serves the provider that needs to know its customer.
     */
    Mono<PaymentSetup> createSetup(Tenant tenant, Subscription subscription);

    /**
     * Checks and completes a payment method BEFORE it is saved: the provider recognizes it
     * (signed mandate, Stripe payment method of the tenant's customer), masks what must be
     * masked, sets {@code provider} and {@code status}. Refuses with 400 what it cannot carry.
     */
    Mono<PaymentMethod> register(Tenant tenant, PaymentMethod paymentMethod, MandateEvidence evidence);

    /** Detaches a deleted payment method (mandate revoked, Stripe method detached from the customer). */
    Mono<Void> detach(Tenant tenant, PaymentMethod paymentMethod);

    /**
     * Presents the payment of an invoice. Returns the transaction with its new status:
     * {@code succeeded}, {@code pending} (expected offline: bank transfer, direct debit presented by
     * the operator), {@code commited} (in progress at the provider) or {@code failed}.
     */
    Mono<Transaction> charge(Tenant tenant, Transaction transaction, Invoice invoice, PaymentMethod paymentMethod);

    /**
     * Reads an event sent by the provider (webhook), signature verified. The manual
     * provider receives none: 501 {@code feature_disabled}.
     */
    Mono<PaymentEvent> parseEvent(String payload, String signature);
}

package graal.systems.billing.adapter;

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

import graal.systems.billing.Invoice;
import graal.systems.billing.Subscription;
import graal.systems.core.Blob;
import graal.systems.core.PaymentMethod;
import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

import java.util.Optional;

public interface MessageSenderAdapter {

    // Step 1
    Mono<Void> sendBillingNotificationMail(Tenant tenant, Subscription subscription, Invoice invoice, PaymentMethod favoriteOrDefaultPaymentMethod);

    // Step 2
    /**
     * The paid-invoice email. {@code attachment} is empty when the invoice has no
     * document (PDF generation turned off, R3.1): the email goes out anyway, without an attachment, and
     * refers to the console (debt 27, 2026-10-06).
     */
    Mono<Void> sendInvoiceMail(Tenant tenant, Subscription subscription, Invoice invoice, Optional<Blob> attachment);

}

package graal.systems.billing.port;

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

import graal.systems.billing.Transaction;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Mono;

import javax.money.MonetaryAmount;
import java.util.Optional;

public interface TransactionManagerInputPort {

    Mono<Page<Transaction>> findTransactions(Tenant tenant, Pageable pageRequest, Optional<String> status);

    Mono<Transaction> findTransactionById(Tenant tenant, String id);

    Mono<Transaction> createTransactionForInvoicePayment(Tenant tenant, String invoiceId, MonetaryAmount amount, String paymentMethodId);

//    Mono<Transaction> deleteTransactionById(Tenant tenant, String id);

    Mono<Void> updateTransactionStatusByRemoteTransactionId(Tenant tenant, String remoteTransactionId, String status);

    /**
     * {@code PATCH /transactions/{id}} (L01, 2026-10-10): the platform administrator records a
     * payment received outside graal-api (bank transfer, presented direct debit), or its failure. {@code status}:
     * {@code succeeded} or {@code failed}; a transaction already settled, or carried by Stripe, is refused.
     */
    Mono<Transaction> settleTransaction(Tenant tenant, String transactionId, String status);
}

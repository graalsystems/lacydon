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

import graal.systems.billing.Transaction;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Optional;

public interface LocalTransactionRepositoryAdapter {

    Mono<Void> deleteTransaction(Tenant tenant, Transaction transaction);

    Mono<Transaction> updateTransaction(Tenant tenant, Transaction transaction);

    Mono<Transaction> updateTransactionStatusByRemoteTransactionId(Tenant tenant, String remoteTransactionId, String status, Instant now);

    Mono<Page<Transaction>> findTransactions(Tenant tenant, Pageable pageable, Optional<String> status);

    Mono<Transaction> findTransactionById(Tenant tenant, String id);

    Mono<Transaction> createTransaction(Tenant tenant, Transaction transaction);

    Mono<Page<Transaction>> findAllTransactions(Pageable pageable, Optional<String> status);

    /**
     * Manually settles a transaction still {@code scheduled} or {@code pending}, outside Stripe; returns the
     * written row, or empty if it was no longer so (concurrent settlement).
     */
    Mono<Transaction> settleTransaction(Tenant tenant, String id, String status, Instant now);

    /** Cancels the open transactions ({@code scheduled}, {@code pending}, {@code commited}) of a voided invoice. */
    Mono<Long> cancelOpenTransactions(Tenant tenant, String invoiceId, Instant now);

    /** All tenants: the manual provider's SEPA direct debits still to be presented, invoice unpaid. */
    reactor.core.publisher.Flux<graal.systems.billing.DueDirectDebit> findDueDirectDebits();

    /** Marks a transaction presented in a SEPA file ({@code pending} → {@code commited}); empty if no longer so. */
    Mono<Transaction> markPresented(Tenant tenant, String id, String batchId, Instant now);
}

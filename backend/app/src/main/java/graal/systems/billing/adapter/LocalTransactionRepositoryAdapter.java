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
     * Solde à la main une transaction encore {@code scheduled} ou {@code pending}, hors Stripe ; rend la
     * ligne écrite, ou vide si elle ne l'était plus (règlement concurrent).
     */
    Mono<Transaction> settleTransaction(Tenant tenant, String id, String status, Instant now);

    /** Annule les transactions encore ouvertes ({@code scheduled}, {@code pending}, {@code commited}) d'une facture annulée. */
    Mono<Long> cancelOpenTransactions(Tenant tenant, String invoiceId, Instant now);

    /** Tous locataires : les prélèvements SEPA du fournisseur manuel encore à présenter, facture impayée. */
    reactor.core.publisher.Flux<graal.systems.billing.DueDirectDebit> findDueDirectDebits();

    /** Marque une transaction présentée dans un fichier SEPA ({@code pending} → {@code commited}) ; vide si elle ne l'était plus. */
    Mono<Transaction> markPresented(Tenant tenant, String id, String batchId, Instant now);
}

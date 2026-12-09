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
import graal.systems.billing.InvoiceItem;
import graal.systems.core.Blob;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Optional;

public interface InvoiceRepositoryAdapter {

    Mono<Page<Invoice>> findInvoices(Tenant tenant, Pageable pageable, Optional<String> status);

    Flux<InvoiceItem> findInvoiceItems(Tenant tenant, Invoice invoice);

    Mono<Page<Invoice>> findAllInvoices(Pageable pageable, Optional<String> status);

    Mono<Blob> downloadInvoiceById(Tenant tenant, String invoiceId);

    Mono<Invoice> findInvoiceById(Tenant tenant, String id);

    Mono<Invoice> createInvoice(Tenant tenant, Invoice invoice);

    Mono<Void> deleteInvoice(Tenant tenant, Invoice invoice);

    Mono<Invoice> updateInvoice(Tenant tenant, Invoice invoice);

    Mono<Void> createInvoiceItems(Tenant tenant, Invoice invoice, List<InvoiceItem> items);

    Mono<Void> uploadInvoice(Tenant tenant, Invoice invoice, Blob blob);

    Flux<Invoice> findUnpaidInvoices(Tenant tenant);

    /** La facture non annulée du locataire qui commence à {@code startPeriod}, ou vide (L01, 2026-10-10). */
    Mono<Invoice> findInvoiceForPeriod(Tenant tenant, java.time.Instant startPeriod);

    /**
     * Vrai si le locataire a DÉJÀ une facture (pas un avoir) qui commence à {@code startPeriod}, annulée comprise
     * (ADR 0089) : l'émission automatique ne réémet jamais un mois qu'un administrateur a annulé par un avoir — la
     * réémission reste un geste explicite ({@code POST /invoices?month=}). Défaut : la facture non annulée seule.
     */
    default Mono<Boolean> anyInvoiceForPeriod(Tenant tenant, java.time.Instant startPeriod) {
        return findInvoiceForPeriod(tenant, startPeriod).hasElement();
    }
}

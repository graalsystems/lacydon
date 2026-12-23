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

import graal.systems.billing.Invoice;
import graal.systems.core.Blob;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.YearMonth;
import java.util.Optional;

public interface InvoiceManagerInputPort {

    Mono<Blob> downloadInvoiceById(Tenant tenant, String invoiceId);

    Mono<Page<Invoice>> findInvoices(Tenant tenant, Pageable pageable, Optional<String> status);

    Mono<Invoice> findInvoiceByInvoiceId(Tenant tenant, String id);

    Mono<Invoice> createInvoice(Tenant tenant, Optional<YearMonth> yearMonth);

    Mono<Invoice> updateInvoice(Tenant tenant, Invoice oldInvoice, Invoice newInvoice);

    Flux<Invoice> findUnpaidInvoices(Tenant tenant);

    Mono<Invoice> deleteInvoiceByInvoiceId(Tenant tenant, String invoiceId);

    /**
     * {@code POST /invoices/{id}/credit-notes} (ADR 0038): cancels an issued invoice with a credit note; returns the
     * credit note.
     */
    Mono<Invoice> cancelInvoice(Tenant tenant, String invoiceId);
}

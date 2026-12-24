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

import graal.systems.billing.InvoiceNumber;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.function.Supplier;

public interface IdentifierGeneratorRepositoryAdapter {

    /**
     * Draws the next number of the invoice and credit note sequence ({@link InvoiceNumber}, decision D7).
     *
     * <p>To be called INSIDE the transaction that writes the document: the sequence stays locked until its commit,
     * and a
     * rollback gives the rank back (no gap, no duplicate). {@code clock} is read AFTER the lock: it dates the
     * document, and
     * its year selects the sequence — two concurrent issues therefore have numbers in the order of their dates.
     * Empty if the sequence does not exist (database not migrated).</p>
     */
    Mono<InvoiceNumber> nextInvoiceNumber(Supplier<Instant> clock);
}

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
     * Tire le numéro suivant de la séquence des factures et avoirs ({@link InvoiceNumber}, décision D7).
     *
     * <p>À appeler DANS la transaction qui écrit le document : la séquence reste verrouillée jusqu'à son commit, et un
     * rollback rend le rang (aucun trou, aucun doublon). {@code clock} est lu APRÈS le verrou : il date le document, et
     * son année choisit la séquence — deux émissions concurrentes ont donc des numéros dans l'ordre de leurs dates.
     * Vide si la séquence n'existe pas (base non migrée).</p>
     */
    Mono<InvoiceNumber> nextInvoiceNumber(Supplier<Instant> clock);
}

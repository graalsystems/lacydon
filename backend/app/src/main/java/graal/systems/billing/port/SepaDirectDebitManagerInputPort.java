package graal.systems.billing.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.SepaDirectDebitBatch;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.util.Optional;

/** {@code POST /sepa/direct-debits} (ADR 0038) : le fichier de prélèvement de l'opérateur, tous locataires. */
public interface SepaDirectDebitManagerInputPort {

    /** Vide s'il n'y a rien à présenter ; administrateur de la plateforme seul. */
    Mono<SepaDirectDebitBatch> createBatch(Optional<LocalDate> collectionDate);
}

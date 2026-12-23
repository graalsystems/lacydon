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

/** {@code POST /sepa/direct-debits} (ADR 0038): the operator's direct debit file, all tenants. */
public interface SepaDirectDebitManagerInputPort {

    /** Empty if there is nothing to present; platform administrator only. */
    Mono<SepaDirectDebitBatch> createBatch(Optional<LocalDate> collectionDate);
}

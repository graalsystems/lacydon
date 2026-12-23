package graal.systems.billing.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.SepaMandate;
import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

import java.time.Instant;

/** The SEPA mandates declared with the manual provider, read for the direct debit file (ADR 0038). */
public interface SepaMandateRepositoryAdapter {

    /** The ACTIVE mandate with this reference in this tenant, IBAN unsealed; empty if missing or revoked. */
    Mono<SepaMandate> findActiveMandate(Tenant tenant, String reference);

    /** Records a presentation: the first one sets {@code first_collection_at} (sequence FRST then RCUR). */
    Mono<Void> markCollected(Tenant tenant, String reference, Instant when);
}

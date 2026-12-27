package graal.systems.support.adapter;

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

import graal.systems.core.Tenant;
import graal.systems.support.Ticket;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

import java.util.Optional;

public interface TicketRepositoryAdapter {

    Flux<Ticket> findTickets(Tenant tenant);

    Flux<Ticket> findAllTickets();

    Mono<Ticket> findTicketById(Tenant tenant, String id);

    Mono<Ticket> createTicket(Optional<Tenant> tenant, Ticket ticket);

    Mono<Void> deleteTicketById(Tenant tenant, String ticketId);

    Mono<Ticket> updateTicket(Tenant tenant, Ticket ticket);

    /** What an earlier acceptance of a sign-up ticket left on it; both {@code null} if there was none. */
    record Acceptance(Instant since, String organizationId) {
    }

    Mono<Acceptance> findAcceptance(Ticket ticket);

    /**
     * Takes an open ticket for one acceptance, in one conditional write: nobody else must have taken it since
     * {@code abandonedBefore}, and the organization on it must still be {@code previousOrganizationId}. True if taken.
     */
    Mono<Boolean> claimAcceptance(Ticket ticket, String previousOrganizationId, String organizationId, Instant now,
                                  Instant abandonedBefore);

    /** Ends a failed acceptance. The organization id stays: it says what to look for if its removal failed. */
    Mono<Void> releaseAcceptance(Ticket ticket, String organizationId);
}

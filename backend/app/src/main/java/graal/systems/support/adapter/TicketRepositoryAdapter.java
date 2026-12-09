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

import java.util.Optional;

public interface TicketRepositoryAdapter {

    Flux<Ticket> findTickets(Tenant tenant);

    Flux<Ticket> findAllTickets();

    Mono<Ticket> findTicketById(Tenant tenant, String id);

    Mono<Ticket> createTicket(Optional<Tenant> tenant, Ticket ticket);

    Mono<Void> deleteTicketById(Tenant tenant, String ticketId);

    Mono<Ticket> updateTicket(Tenant tenant, Ticket ticket);
}

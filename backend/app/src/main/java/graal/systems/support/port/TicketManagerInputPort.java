package graal.systems.support.port;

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

public interface TicketManagerInputPort {

    Flux<Ticket> findTickets(Tenant tenant);

    Mono<Ticket> findTicketByTicketId(Tenant tenant, String id);

    /** Sans preuve de consentement : un mandat SEPA déclaré par ce chemin n'en portera aucune. */
    default Mono<Ticket> createTicket(Optional<Tenant> tenant, Ticket ticket, Boolean validChallenge) {
        return createTicket(tenant, ticket, validChallenge, graal.systems.support.SignatureEvidence.none());
    }

    /**
     * {@code POST /tickets}. {@code evidence} : l'adresse et le navigateur de qui envoie le formulaire,
     * gardés avec un mandat SEPA déclaré à l'inscription.
     */
    Mono<Ticket> createTicket(Optional<Tenant> tenant, Ticket ticket, Boolean validChallenge, graal.systems.support.SignatureEvidence evidence);

    Mono<Ticket> updateTicket(Tenant tenant, Ticket oldTicket, Ticket newTicket);

    Mono<Ticket> deleteTicketByTicketId(Tenant tenant, String ticketId);
}

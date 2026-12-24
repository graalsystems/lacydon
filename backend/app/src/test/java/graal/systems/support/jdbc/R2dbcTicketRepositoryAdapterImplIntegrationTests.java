package graal.systems.support.jdbc;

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


import org.springframework.test.context.ActiveProfiles;
import com.ninja_squad.dbsetup.DbSetup;
import com.ninja_squad.dbsetup.DbSetupTracker;
import com.ninja_squad.dbsetup.destination.Destination;
import com.ninja_squad.dbsetup.operation.CompositeOperation;
import graal.systems.core.Tenant;
import graal.systems.core.Company;
import graal.systems.core.Contact;
import graal.systems.support.SubscriptionDetails;
import graal.systems.support.Ticket;
import graal.systems.support.adapter.TicketRepositoryAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import static com.ninja_squad.dbsetup.Operations.deleteAllFrom;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("jdbc-support-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class R2dbcTicketRepositoryAdapterImplIntegrationTests {

    private static DbSetupTracker TRACKER = new DbSetupTracker();

    @Autowired
    private Destination destination;

    @Autowired
    private TicketRepositoryAdapter ticketRepositoryAdapter;

    @BeforeEach
    public void init() {
        TRACKER.launchIfNecessary(new DbSetup(this.destination, CompositeOperation.sequenceOf(deleteAllFrom("s_support.ticket"))));
    }

    @Test
    public void findTicketById() {

        // Given
        Tenant tenant = getTenant();
        Ticket ticket = getTicket();
        ticket = this.ticketRepositoryAdapter.createTicket(Optional.of(tenant), ticket).block();

        // When
        Ticket result = this.ticketRepositoryAdapter.findTicketById(tenant, ticket.getId()).block();

        // Then
        assertThat(result).isEqualTo(ticket);
    }

    @Test
    public void deleteTicketByTicket() {

        // Given
        Tenant tenant = getTenant();
        Ticket ticket = getTicket();
        ticket = this.ticketRepositoryAdapter.createTicket(Optional.of(tenant), ticket).block();

        // When
        this.ticketRepositoryAdapter.deleteTicketById(tenant, ticket.getId()).block();
        Ticket result = this.ticketRepositoryAdapter.findTicketById(tenant, ticket.getId()).block();

        // Then
        assertThat(result).isNull();
    }

    private Ticket getTicket() {
        Ticket ticket = new Ticket();
        ticket.setId("id-1");
        ticket.setTitle("Please, create me a tenant");
        // The domain opens a ticket with this status before the repository (which reads it without a fallback).
        ticket.setStatus(graal.systems.support.TicketStatus.OPEN);
        ticket.setTenantId("platform-demo-azure"); // set by the repository from the tenant
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        ticket.setCreated(now);
        ticket.setUpdated(now);
        SubscriptionDetails details = new SubscriptionDetails();
        Company company = new Company();
        company.setName("ACME");
        details.setCompany(company);
        Contact contact = new Contact();
        contact.setEmail("me@me.me");
        details.setContact(contact);
        details.setSupportPlan("basic");
        ticket.setDetails(details);
        return ticket;
    }

    private Tenant getTenant() {
        Tenant tenant = new Tenant();
        tenant.setId("platform-demo-azure");
        return tenant;
    }
}

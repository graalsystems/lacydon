package graal.systems.support.domain;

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

import graal.systems.core.ConflictException;
import graal.systems.core.Contact;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.date.InstantFactory;
import graal.systems.support.*;
import graal.systems.support.adapter.*;
import graal.systems.support.port.ActionManagerInputPort;
import graal.systems.support.port.TenantManagerInputPort;
import graal.systems.support.port.TicketManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ActionManager implements ActionManagerInputPort {

    /** An acceptance older than this was interrupted: its replica stopped before the end. */
    private static final Duration ABANDONED_AFTER = Duration.ofMinutes(15);

    private static final Pattern MAIL_ADDRESS = Pattern.compile("\\S*@\\S*");

    /** The one thing asked of a ticket. The type was not looked at: "reject" created the organization too. */
    private static final String ACCEPT = "accept";

    private final TenantManagerInputPort tenantManagerInputPort;
    private final TicketManagerInputPort ticketManagerInputPort;
    private final TenantBillingAdapter tenantBillingAdapter;
    private final PaymentMethodAdapter paymentMethodAdapter;
    private final UserRepositoryAdapter userRepositoryAdapter;
    private final MessageSenderAdapter messageSenderAdapter;
    private final RoleAssignmentRepositoryAdapter roleAssignmentRepositoryAdapter;
    /** The vault (ADR 0015): opens the IBAN of a SEPA mandate declared at signup ({@link SignupSepaMandate}). */
    private final graal.systems.core.adapter.TenantSecretStore secrets;
    private final TicketRepositoryAdapter ticketRepositoryAdapter;
    private final InstantFactory instantFactory;

    @Override
    public Mono<Action> execute(Ticket ticket, Action action) {
        if (!ACCEPT.equals(action.getType())) {
            return Mono.error(StandardErrorCodes.TICKET_ACTION_INVALID.wrapAsException());
        }
        // S0: pattern switch (JDK 17 preview) rewritten as instanceof, identical behavior.
        if (ticket.getDetails() instanceof SubscriptionDetails e) {
            return doSubscribe(ticket, action, e);
        }
        return refused(ticket, "it is not a sign-up request");
    }

    private Mono<Action> doSubscribe(Ticket ticket, Action action, SubscriptionDetails e) {
        Tenant tenant = new Tenant();
        Metadata metadata = new Metadata();
        tenant.setMetadata(metadata);

        if (e.getCompany() != null && StringUtils.isNotBlank(e.getCompany().getName())) {
            tenant.setName(e.getCompany().getName());
            tenant.setDescription(e.getCompany().getName());
            metadata.set("company", e.getCompany());
            tenant.setType("enterprise");
        } else {
            tenant.setName(e.getContact().getFirstName() + "'s tenant");
            tenant.setDescription(e.getContact().getFirstName() + "'s tenant");
            tenant.setType("personal");
        }
        metadata.set("contact", withoutPassword(e.getContact()));
        tenant.setSku("local");
        tenant.setEmail(e.getContact().getEmail());

        String organizationId = UUID.randomUUID().toString();
        tenant.setId(organizationId);

        return take(ticket, organizationId)
                .then(Mono.defer(() -> subscribe(ticket, action, e, tenant))
                        // Logged here: the caller may be gone.
                        .doOnError(error -> log.warn("Acceptance of ticket {} failed", ticket.getId(), error))
                        // Nothing is under way any more: a second try is possible at once.
                        .onErrorResume(error -> release(ticket, organizationId).then(Mono.error(error))))
                // A caller that hangs up cancels its subscription: `cache` never cancels its source, so an
                // acceptance that has begun goes to its end instead of leaving an organization half made.
                .cache();
    }

    /**
     * Takes the ticket for this acceptance before anything is created, with the id of the organization to come. One
     * acceptance at a time, on every replica. An organization left by an interrupted acceptance is never removed
     * here: somebody may be using it.
     */
    private Mono<Void> take(Ticket ticket, String organizationId) {
        if (ticket.getStatus() != TicketStatus.OPEN) {
            return refused(ticket, "it is not open");
        }
        Instant now = this.instantFactory.now();
        Instant abandonedBefore = now.minus(ABANDONED_AFTER);
        return this.ticketRepositoryAdapter.findAcceptance(ticket)
                // Deleted since it was read: nothing may be created without a claim.
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.TICKET_NOT_FOUND.wrapAsException(ticket.getId())))
                .flatMap(last -> {
                    if (last.since() != null && !last.since().isBefore(abandonedBefore)) {
                        return refused(ticket, "an acceptance is under way");
                    }
                    Mono<Void> claim = this.ticketRepositoryAdapter
                            .claimAcceptance(ticket, last.organizationId(), organizationId, now, abandonedBefore)
                            // Taken or closed since it was read.
                            .flatMap(taken -> taken ? Mono.<Void>empty()
                                    : refused(ticket, "another acceptance took it"));
                    if (last.organizationId() == null) {
                        return claim;
                    }
                    return this.tenantManagerInputPort.findTenantById(last.organizationId())
                            .hasElement()
                            .flatMap(exists -> exists
                                    ? refused(ticket, "organization " + last.organizationId()
                                    + ", left by an earlier acceptance, still exists: delete it, or close the ticket")
                                    : claim);
                });
    }

    private static <T> Mono<T> refused(Ticket ticket, String why) {
        return Mono.error(new ConflictException(StandardErrorCodes.TICKET_NOT_ACCEPTABLE.getError(ticket.getId(), why)));
    }

    private Mono<Void> release(Ticket ticket, String organizationId) {
        return this.ticketRepositoryAdapter.releaseAcceptance(ticket, organizationId)
                // The failure that brought us here is the one to report.
                .onErrorResume(error -> {
                    log.error("Ticket {} of a failed sign-up could not be released", ticket.getId(), error);
                    return Mono.empty();
                });
    }

    private Mono<Action> subscribe(Ticket ticket, Action action, SubscriptionDetails e, Tenant tenant) {
        log.debug("Create tenant for subscription of ticket {}", ticket.getId());
        return this.tenantManagerInputPort.createTenant(tenant)
                .flatMap(t -> {
                    // Create admin user for tenant
                    return Mono.defer(() -> createUser(t, e))
                            .flatMap(u -> createTenantAdminRoleAssignment(t, u))
                            // create subscription
                            .then(Mono.defer(() -> createSubscription(t, e)))
                            // create payment method (SEPA: the IBAN seal leaves the ticket HERE, once signed)
                            .then(Mono.defer(() -> createPaymentMethod(t, e)))
                            // close ticket: assembled AFTER the seal removal, the closure writes the ticket without it
                            .then(Mono.defer(() -> closeTicket(ticket)))
                            // The ticket stays open: the second try starts from nothing.
                            .onErrorResume(error -> removeTenant(t).then(Mono.error(error)))
                            .then(sendWelcomeMail(e, t))
                            .thenReturn(action);
                });
    }

    /** What the organization keeps of the person who asked for it: never their password. */
    private static Contact withoutPassword(Contact contact) {
        Contact kept = new Contact();
        kept.setFirstName(contact.getFirstName());
        kept.setLastName(contact.getLastName());
        kept.setEmail(contact.getEmail());
        kept.setPhone(contact.getPhone());
        return kept;
    }

    private Mono<Void> removeTenant(Tenant tenant) {
        return this.tenantManagerInputPort.deleteTenant(tenant.getId())
                // The failure that brought us here is the one to report.
                .onErrorResume(error -> {
                    log.error("Tenant {} of a failed sign-up could not be removed", tenant.getId(), error);
                    return Mono.empty();
                });
    }

    private Mono<Void> sendWelcomeMail(SubscriptionDetails e, Tenant t) {
        return this.messageSenderAdapter.sendWelcomeMail(t, e.getContact().getFirstName(), e.getContact().getEmail())
                .onErrorResume((error) -> {
                    // A relay quotes the address it refuses.
                    log.warn("Can not send the welcome message of tenant {}: {}", t.getId(),
                            MAIL_ADDRESS.matcher(ExceptionUtils.getRootCauseMessage(error)).replaceAll("[address]"));
                    return Mono.just(t).then();
                });
    }

    private Mono<Void> closeTicket(Ticket ticket) {
        // Under the organization the ticket is filed under, not necessarily the platform's.
        return this.tenantManagerInputPort.findTenantById(ticket.getTenantId())
                .flatMap(tenant -> {
                    log.debug("Close ticket {}", ticket.getId());
                    ticket.setStatus(TicketStatus.CLOSED);
                    return this.ticketManagerInputPort.updateTicket(tenant, ticket, ticket);
                })
                .then();
    }

    private Mono<Void> createPaymentMethod(Tenant tenant, SubscriptionDetails e) {
        log.debug("Create payment method for tenant {}", tenant.getId());
        if (e.getPaymentMethod() != null && e.getPaymentMethod().getDetails() instanceof graal.systems.core.SepaDetails) {
            // Mandate declared at signup: the IBAN sealed in the ticket is opened for the single call to billing.
            return Mono.defer(() -> {
                SignupSepaMandate.Opened opened = SignupSepaMandate.open(this.secrets, e.getPaymentMethod());
                return this.paymentMethodAdapter.declareSepaMandate(tenant, opened.paymentMethod(), opened.evidence())
                        // Once signed, the IBAN lives sealed under the tenant's vault: the closed ticket no longer keeps it.
                        .then(Mono.fromRunnable(() -> SignupSepaMandate.forget(e.getPaymentMethod())));
            });
        }
        return this.paymentMethodAdapter.createPaymentMethod(tenant, e.getPaymentMethod());
    }

    private Mono<Void> createTenantAdminRoleAssignment(Tenant tenant, User user) {
        log.debug("Create admin permissions for user {} of tenant {}", user.getId(), tenant.getId());
        return this.roleAssignmentRepositoryAdapter.createTenantAdminRoleAssignment(tenant, user);
    }

    private Mono<Void> createSubscription(Tenant tenant, SubscriptionDetails details) {
        log.debug("Create subscription for tenant");
        return this.tenantBillingAdapter.createSubscription(tenant, details);
    }

    private Mono<User> createUser(Tenant tenant, SubscriptionDetails details) {
        User user = new User();
        user.setUsername("admin");
        user.setLocked(true);
        // Sealed in the ticket (SubscriptionTicketSecrets): unsealed for this single call. A ticket from before
        // sealing still carries the clear value, returned as is by the vault.
        user.setPassword(graal.systems.support.SubscriptionTicketSecrets.openPassword(this.secrets, details.getContact().getPassword()));
        user.setEmail(details.getContact().getEmail());
        user.setFirstname(details.getContact().getFirstName());
        user.setLastname(details.getContact().getLastName());
        log.debug("Create admin user for tenant {}", tenant.getId());

        // The seal leaves the ticket HERE, at assembly, hence before closeTicket (assembled further down, under
        // Mono.defer) writes the closed ticket: the closed ticket no longer carries any password.
        details.getContact().setPassword(null);

        return this.userRepositoryAdapter.createUser(tenant, user);
    }
}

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

import graal.systems.core.Contact;
import graal.systems.core.Metadata;
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.support.*;
import graal.systems.support.adapter.*;
import graal.systems.support.port.ActionManagerInputPort;
import graal.systems.support.port.TenantManagerInputPort;
import graal.systems.support.port.TicketManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ActionManager implements ActionManagerInputPort {

    private final TenantManagerInputPort tenantManagerInputPort;
    private final TicketManagerInputPort ticketManagerInputPort;
    private final TenantBillingAdapter tenantBillingAdapter;
    private final PaymentMethodAdapter paymentMethodAdapter;
    private final UserRepositoryAdapter userRepositoryAdapter;
    private final MessageSenderAdapter messageSenderAdapter;
    private final RoleAssignmentRepositoryAdapter roleAssignmentRepositoryAdapter;
    /** The vault (ADR 0015): opens the IBAN of a SEPA mandate declared at signup ({@link SignupSepaMandate}). */
    private final graal.systems.core.adapter.TenantSecretStore secrets;

    @Override
    public Mono<Action> execute(Ticket ticket, Action action) {
        // S0: pattern switch (JDK 17 preview) rewritten as instanceof, identical behavior.
        if (ticket.getDetails() instanceof SubscriptionDetails e) {
            return doSubscribe(ticket, action, e);
        }
        return Mono.error(StandardErrorCodes.UNKNOWN.wrapAsException());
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

        log.debug("Create tenant {} for subscription", tenant);
        return this.tenantManagerInputPort.createTenant(tenant)
                .flatMap(t -> {
                    // Create admin user for tenant
                    return createUser(t, e)
                            .flatMap(u -> createTenantAdminRoleAssignment(t, u))
                            // create subscription
                            .then(Mono.defer(() -> createSubscription(t, e)))
                            // create payment method (SEPA: the IBAN seal leaves the ticket HERE, once signed)
                            .then(Mono.defer(() -> createPaymentMethod(t, e)))
                            // close ticket: assembled AFTER the seal removal, the closure writes the ticket without it
                            .then(Mono.defer(() -> closeTicket(ticket)))
                            // The ticket stays open: without this, a second try would create a second organization.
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
                    log.warn("Can not send welcome mail to {} ({}/{})", e.getContact().getEmail(), t.getName(), t.getId(), error);
                    return Mono.just(t).then();
                });
    }

    private Mono<Void> closeTicket(Ticket ticket) {
        return this.tenantManagerInputPort.findTenantById(SharedConstants.ADMIN_TENANT)
                .flatMap(tenant -> {
                    log.debug("Close ticket {}", ticket.getId());
                    ticket.setStatus(TicketStatus.CLOSED);
                    return this.ticketManagerInputPort.updateTicket(tenant, ticket, ticket);
                })
                .then();
    }

    private Mono<Void> createPaymentMethod(Tenant tenant, SubscriptionDetails e) {
        log.debug("Create method payment {} for tenant {}", e.getPaymentMethod(), tenant);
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
        log.debug("Create admin permissions for user {} for subscription", user);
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
        log.debug("Create admin user {} for tenant", user);

        // The seal leaves the ticket HERE, at assembly, hence before closeTicket (assembled further down, under
        // Mono.defer) writes the closed ticket: the closed ticket no longer carries any password.
        details.getContact().setPassword(null);

        return this.userRepositoryAdapter.createUser(tenant, user);
    }
}

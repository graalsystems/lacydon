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
    /** Le coffre (ADR 0015) : ouvre l'IBAN d'un mandat SEPA déclaré à l'inscription ({@link SignupSepaMandate}). */
    private final graal.systems.core.adapter.TenantSecretStore secrets;

    @Override
    public Mono<Action> execute(Ticket ticket, Action action) {
        // S0 : switch à patrons (avant-première JDK 17) réécrit en instanceof, comportement identique.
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
        metadata.set("contact", e.getContact());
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
                            // create payment method (SEPA : le scellé de l'IBAN quitte le ticket ICI, une fois signé)
                            .then(Mono.defer(() -> createPaymentMethod(t, e)))
                            // close ticket : assemblé APRÈS le retrait du scellé, la fermeture écrit le ticket sans lui
                            .then(Mono.defer(() -> closeTicket(ticket)))
                            .then(sendWelcomeMail(e, t))
                            .thenReturn(action);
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
            // Mandat déclaré à l'inscription : l'IBAN scellé dans le ticket est ouvert pour le seul appel à billing.
            return Mono.defer(() -> {
                SignupSepaMandate.Opened opened = SignupSepaMandate.open(this.secrets, e.getPaymentMethod());
                return this.paymentMethodAdapter.declareSepaMandate(tenant, opened.paymentMethod(), opened.evidence())
                        // Signé, l'IBAN vit scellé sous le coffre du locataire : le ticket fermé ne le garde plus.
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
        // Scellé dans le ticket (SubscriptionTicketSecrets) : descellé pour ce seul appel. Un ticket d'avant le
        // scellement porte encore le clair, rendu tel quel par le coffre.
        user.setPassword(graal.systems.support.SubscriptionTicketSecrets.openPassword(this.secrets, details.getContact().getPassword()));
        user.setEmail(details.getContact().getEmail());
        user.setFirstname(details.getContact().getFirstName());
        user.setLastname(details.getContact().getLastName());
        log.debug("Create admin user {} for tenant", user);

        // Le scellé quitte le ticket ICI, à l'assemblage, donc avant que closeTicket (assemblé plus loin, sous
        // Mono.defer) n'écrive le ticket fermé : le ticket fermé ne porte plus aucun mot de passe.
        details.getContact().setPassword(null);

        return this.userRepositoryAdapter.createUser(tenant, user);
    }
}

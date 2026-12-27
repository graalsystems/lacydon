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

import graal.systems.core.PaymentMethod;
import graal.systems.core.Tenant;
import graal.systems.core.TrialDetails;
import graal.systems.core.date.InstantFactory;
import graal.systems.support.StandardErrorCodes;
import graal.systems.support.SubscriptionDetails;
import graal.systems.support.Ticket;
import graal.systems.support.TicketStatus;
import graal.systems.support.adapter.MessageSenderAdapter;
import graal.systems.support.adapter.TicketRepositoryAdapter;
import graal.systems.support.port.TicketManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class TicketManager implements TicketManagerInputPort {

    private final TicketRepositoryAdapter ticketRepositoryAdapter;
    private final MessageSenderAdapter messageSenderAdapter;
    private final InstantFactory instantFactory;
    private final graal.systems.security.rbac.RbacService rbacService;
    /** The vault (ADR 0015): the IBAN of a SEPA mandate declared at signup is sealed in the ticket. */
    private final graal.systems.core.adapter.TenantSecretStore secrets;

    /**
     * The PLATFORM administrator (2026-10-03). Before: any token whose {@code iss} ends with
     * {@code realms/admin} — including an Application or a job identity of the {@code graal-admin}
     * tenant, without the {@code platform-admin} role. Guard: {@code PlatformAdministratorOnlyTest}.
     */
    private Mono<Boolean> isAdmin() {
        return this.rbacService.isPlatformAdministrator();
    }

    // true for an anonymous or ordinary user, false for the PLATFORM administrator
    // (2026-10-03; before, any token of the admin realm). isPlatformAdministrator returns false without
    // authentication.
    // Since 2026-10-06 (SEC-8), a token presented on POST /tickets is verified (GraalSecurityConfig,
    // TOKEN_PASSTHROUGH_MATCHER): before, it was never decoded there and the administrator passed for anonymous.
    private Mono<Boolean> isAnonymousOrNonAdmin() {
        return this.rbacService.isPlatformAdministrator().map(admin -> !admin);
    }

    /**
     * No authentication: the public route {@code POST /tickets} called without a token (a token that is
     * present is always decoded, even on a public route: {@code GraalSecurityConfig}).
     */
    static Mono<Boolean> isAnonymous() {
        return org.springframework.security.core.context.ReactiveSecurityContextHolder.getContext()
                .map(context -> context.getAuthentication() == null || !context.getAuthentication().isAuthenticated()
                        || context.getAuthentication() instanceof org.springframework.security.authentication.AnonymousAuthenticationToken)
                .defaultIfEmpty(true);
    }

    @Override
    public Flux<Ticket> findTickets(Tenant tenant) {
        // Reading reserved to /tenant/admin (2026-10-05): a member WITHOUT an assignment read other people's tickets.
        // "The author sees their own" awaits the recording of the author (a ticket carries none).
        return isAdmin().flatMapMany(isAdmin -> isAdmin ? this.ticketRepositoryAdapter.findAllTickets()
                : asTenantAdministrator(tenant, Mono.defer(() -> this.ticketRepositoryAdapter.findTickets(tenant).collectList())).flatMapMany(Flux::fromIterable));
    }

    @Override
    public Mono<Ticket> findTicketByTicketId(Tenant tenant, String id) {
        return asTenantAdministrator(tenant, Mono.defer(() -> this.ticketRepositoryAdapter.findTicketById(tenant, id)));
    }

    @Override
    public Mono<Ticket> createTicket(Optional<Tenant> tenant, Ticket ticket, Boolean validChallenge, graal.systems.support.SignatureEvidence evidence) {

        // Never the whole ticket in the log: it carries, up to here, the password and the IBAN IN CLEAR.
        log.info("Creating new ticket \"{}\" ({})...", ticket.getTitle(),
                ticket.getDetails() == null ? null : ticket.getDetails().getClass().getSimpleName());

        // SEC-8 (2026-10-06): WITHOUT an account, every ticket requires a solved ALTCHA challenge (the site's
        // contact form), no longer only a subscription request. Before, an anonymous user opened as many
        // "issue" tickets as they wanted, bounded only by the rate limit (TicketCreationRateLimit).
        Mono<Boolean> challengeIfAnonymous = Boolean.TRUE.equals(validChallenge) ? Mono.just(true)
                : isAnonymous().flatMap(anonymous -> anonymous
                ? Mono.<Boolean>error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("challenge"))
                : Mono.just(true));

        return challengeIfAnonymous.then(isAnonymousOrNonAdmin()).flatMap(isAnonymousOrNonAdmin -> {

            log.info("... with admin? {}", !isAnonymousOrNonAdmin);

            Instant now = this.instantFactory.now();
            ticket.setUpdated(now);
            ticket.setCreated(now);
            ticket.setStatus(TicketStatus.OPEN);

            if ((validChallenge == null || !validChallenge) && ticket.getDetails() instanceof SubscriptionDetails) {
                if (isAnonymousOrNonAdmin) {
                    log.warn("Can not create new ticket without challenge for anonymous or user access");
                    return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("challenge"));
                } else {
                    log.info("Creating new ticket without challenge for admin access");
                }
            }

            Mono<Ticket> mono = Mono.just(ticket);
            // Hide sensible payment informations and create payment method if necessary
            if (ticket.getDetails() instanceof SubscriptionDetails d) {
                // The future administrator's password is sealed BEFORE any write (ADR 0015): the
                // persisted ticket never carries it in clear (SubscriptionTicketSecrets).
                mono = mono.doOnNext(t -> graal.systems.support.SubscriptionTicketSecrets.sealNewPassword(this.secrets, d.getContact()));
                mono = mono.flatMap(t -> getOrChangePaymentMethod(d, evidence, now)
                        .map(p -> {
                            d.setPaymentMethod(p);
                            return t;
                        }));
            }

            ticket.setId(ticket.getId() == null ? UUID.randomUUID().toString() : ticket.getId());

            log.info("Creating new ticket {}", ticket.getId());

            return mono
                    .flatMap(t -> this.ticketRepositoryAdapter.createTicket(tenant, ticket)
                            .flatMap(result -> sendBusinessNotificationMessage(result).thenReturn(result))
                    );
        });
    }

    private Mono<Void> sendBusinessNotificationMessage(Ticket ticket) {
        return this.messageSenderAdapter.sendBusinessNotificationMessage(ticket)
                .onErrorResume((error) -> {
                    log.warn("Can not send notification", error);
                    return Mono.just(ticket).then();
                });
    }

    /**
     * The means of payment of a subscription request, as the ticket keeps it until the tenant is
     * created ({@link ActionManager}), with the MANUAL payment provider (ADR 0036):
     * <ul>
     *   <li>trial and bank transfer ({@code in_person}): kept, without the metadata keys the platform writes itself;</li>
     *   <li>SEPA direct debit: declared mandate, IBAN checked then sealed, proof of consent kept
     *       ({@link SignupSepaMandate}); billing draws the RUM and signs the mandate at tenant creation,
     *       then the seal leaves the ticket before its closure is written. As long as the ticket is
     *       open it keeps the seal and the proof in the database, but the API never returns them (only the masked
     *       IBAN);</li>
     *   <li>card and PayPal: 400 {@code PAYMENT_METHOD_NOT_ACCEPTED}, even when Stripe is configured — a
     *       card is registered at Stripe for the Stripe customer OF the tenant, which does not exist yet, and by
     *       Stripe.js in the console (ADR 0038 §4): its number never goes through graal, hence never through
     *       a ticket.</li>
     * </ul>
     * Before 2026-10-19: any means other than the trial answered 501 {@code support-subscription-external-payment}
     * (the legacy draft, {@code changePaymentMethodToExternalPaymentMethod}, had never been written).
     */
    private Mono<PaymentMethod> getOrChangePaymentMethod(SubscriptionDetails d, graal.systems.support.SignatureEvidence evidence, Instant now) {
        // A subscription without a means of payment came out as NPE, hence 500 (2026-10-06): 400 that names the field.
        if (d.getPaymentMethod() == null || d.getPaymentMethod().getDetails() == null) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("payment_method"));
        }
        graal.systems.core.Details details = d.getPaymentMethod().getDetails();
        if (details instanceof TrialDetails || details instanceof graal.systems.core.InPersonDetails) {
            return keepPaymentMethod(d);
        }
        if (details instanceof graal.systems.core.SepaDetails sepa) {
            return Mono.defer(() -> Mono.just(SignupSepaMandate.declare(this.secrets, d.getPaymentMethod(), sepa, evidence, now)));
        }
        if (details instanceof graal.systems.core.CreditCardDetails) {
            return Mono.error(StandardErrorCodes.PAYMENT_METHOD_NOT_ACCEPTED.wrapAsException("credit_card",
                    "register the card from the console once the tenant exists"));
        }
        if (details instanceof graal.systems.core.PaypalDetails) {
            return Mono.error(StandardErrorCodes.PAYMENT_METHOD_NOT_ACCEPTED.wrapAsException("paypal",
                    "register the account from the console once the tenant exists"));
        }
        return Mono.error(StandardErrorCodes.UNKNOWN.wrapAsException());
    }

    private Mono<PaymentMethod> keepPaymentMethod(SubscriptionDetails e) {
        graal.systems.support.SubscriptionTicketSecrets.keepInternalKeys(null, e.getPaymentMethod());
        return Mono.just(e.getPaymentMethod());
    }

    @Override
    public Mono<Ticket> updateTicket(Tenant tenant, Ticket oldTicket, Ticket newTicket) {
        return asTenantAdministrator(tenant, Mono.defer(() -> {
            Instant now = this.instantFactory.now();
            newTicket.setUpdated(now);
            // A PATCH that sets a clear password does not write it in clear either.
            if (newTicket.getDetails() instanceof SubscriptionDetails d) {
                graal.systems.core.Details paidWith = paymentDetails(newTicket);
                if (!isNamedOnly(paidWith) && !paidWith.equals(paymentDetails(oldTicket))) {
                    return Mono.error(StandardErrorCodes.PAYMENT_METHOD_NOT_ACCEPTED.wrapAsException(nameOf(paidWith),
                            "whoever subscribes declares it, in the request itself"));
                }
                graal.systems.support.SubscriptionTicketSecrets.sealUpdate(this.secrets, oldTicket, d);
            }
            return this.ticketRepositoryAdapter.updateTicket(tenant, newTicket);
        }));
    }

    private static graal.systems.core.Details paymentDetails(Ticket ticket) {
        return ticket.getDetails() instanceof SubscriptionDetails d && d.getPaymentMethod() != null ? d.getPaymentMethod().getDetails() : null;
    }

    /** No account and no card: nothing to seal, and no consent to prove. */
    private static boolean isNamedOnly(graal.systems.core.Details details) {
        return details == null || details instanceof TrialDetails || details instanceof graal.systems.core.InPersonDetails;
    }

    private static String nameOf(graal.systems.core.Details details) {
        return switch (details) {
            case graal.systems.core.SepaDetails sepa -> "sepa";
            case graal.systems.core.CreditCardDetails card -> "credit_card";
            case graal.systems.core.PaypalDetails paypal -> "paypal";
            default -> "unknown";
        };
    }

    @Override
    public Mono<Ticket> deleteTicketByTicketId(Tenant tenant, String ticketId) {
        return asTenantAdministrator(tenant, Mono.defer(() -> {
            return this.findTicketByTicketId(tenant, ticketId)
                    .flatMap(t -> this.ticketRepositoryAdapter.deleteTicketById(tenant, t.getId())
                            .thenReturn(t))
                    ;
        }));
    }

    /**
     * Sweep of the writes (2026-10-03): NO permission check — any user of the tenant, even
     * without an assignment, modified and deleted the support tickets of the whole tenant (creation remains open:
     * public route). Now {@code /tenant/admin} on the tenant (the Tenant Administrator).
     */
    private <T> Mono<T> asTenantAdministrator(Tenant tenant, Mono<T> work) {
        return this.rbacService.doIfPermission(tenant, graal.systems.security.rbac.CommonActions.TENANT, tenant.getId(),
                graal.systems.security.rbac.CommonActions.TENANT_ADMIN, work);
    }
}

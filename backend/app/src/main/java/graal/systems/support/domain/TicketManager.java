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
    /** Le coffre (ADR 0015) : l'IBAN d'un mandat SEPA déclaré à l'inscription est scellé dans le ticket. */
    private final graal.systems.core.adapter.TenantSecretStore secrets;

    /**
     * L'administrateur de la PLATEFORME (2026-10-03). Avant : tout jeton dont {@code iss} finit par
     * {@code realms/admin} — une Application ou une identité de job du locataire {@code graal-admin}
     * comprises, sans le rôle {@code platform-admin}. Garde : {@code PlatformAdministratorOnlyTest}.
     */
    private Mono<Boolean> isAdmin() {
        return this.rbacService.isPlatformAdministrator();
    }

    // vrai pour un anonyme ou un utilisateur ordinaire, faux pour l'administrateur de la PLATEFORME
    // (2026-10-03 ; avant, tout jeton du realm admin). isPlatformAdministrator rend faux sans authentification.
    // Depuis le 2026-10-06 (SEC-8), un jeton présenté sur POST /tickets est vérifié (GraalSecurityConfig,
    // TOKEN_PASSTHROUGH_MATCHER) : avant, il n'y était jamais décodé et l'administrateur passait pour anonyme.
    private Mono<Boolean> isAnonymousOrNonAdmin() {
        return this.rbacService.isPlatformAdministrator().map(admin -> !admin);
    }

    /**
     * Aucune authentification : la route publique {@code POST /tickets} appelée sans jeton (un jeton
     * présent est toujours décodé, même sur une route publique : {@code GraalSecurityConfig}).
     */
    static Mono<Boolean> isAnonymous() {
        return org.springframework.security.core.context.ReactiveSecurityContextHolder.getContext()
                .map(context -> context.getAuthentication() == null || !context.getAuthentication().isAuthenticated()
                        || context.getAuthentication() instanceof org.springframework.security.authentication.AnonymousAuthenticationToken)
                .defaultIfEmpty(true);
    }

    @Override
    public Flux<Ticket> findTickets(Tenant tenant) {
        // Lecture réservée à /tenant/admin (2026-10-05) : un membre SANS affectation lisait les tickets des autres.
        // « L'auteur voit les siens » attend l'enregistrement de l'auteur (un ticket n'en porte aucun).
        return isAdmin().flatMapMany(isAdmin -> isAdmin ? this.ticketRepositoryAdapter.findAllTickets()
                : asTenantAdministrator(tenant, Mono.defer(() -> this.ticketRepositoryAdapter.findTickets(tenant).collectList())).flatMapMany(Flux::fromIterable));
    }

    @Override
    public Mono<Ticket> findTicketByTicketId(Tenant tenant, String id) {
        return asTenantAdministrator(tenant, Mono.defer(() -> this.ticketRepositoryAdapter.findTicketById(tenant, id)));
    }

    @Override
    public Mono<Ticket> createTicket(Optional<Tenant> tenant, Ticket ticket, Boolean validChallenge, graal.systems.support.SignatureEvidence evidence) {

        // Jamais le ticket entier dans le journal : il porte, jusqu'ici, le mot de passe et l'IBAN EN CLAIR.
        log.info("Creating new ticket \"{}\" ({})...", ticket.getTitle(),
                ticket.getDetails() == null ? null : ticket.getDetails().getClass().getSimpleName());

        // SEC-8 (2026-10-06) : SANS compte, tout ticket exige un défi ALTCHA résolu (le formulaire de
        // contact du site), plus seulement une demande d'abonnement. Avant, un anonyme ouvrait autant de
        // tickets « issue » qu'il voulait, bornés par la seule limite de débit (TicketCreationRateLimit).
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
                // Le mot de passe du futur administrateur est scellé AVANT toute écriture (ADR 0015) : le
                // ticket persisté ne le porte jamais en clair (SubscriptionTicketSecrets).
                mono = mono.doOnNext(t -> graal.systems.support.SubscriptionTicketSecrets.sealPassword(this.secrets, d.getContact()));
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
     * Le moyen de paiement d'une demande d'abonnement, tel que le ticket le garde jusqu'à la création du
     * locataire ({@link ActionManager}), avec le fournisseur de paiement MANUEL (ADR 0036) :
     * <ul>
     *   <li>essai et virement ({@code in_person}) : gardés tels quels, ils ne portent rien de sensible ;</li>
     *   <li>prélèvement SEPA : mandat déclaré, IBAN vérifié puis scellé, preuve du consentement gardée
     *       ({@link SignupSepaMandate}) ; billing tire la RUM et signe le mandat à la création du locataire,
     *       puis le scellé quitte le ticket avant que sa fermeture ne soit écrite. Le ticket tant qu'il est
     *       ouvert garde le scellé et la preuve en base, mais l'API ne les rend jamais (seul l'IBAN masqué) ;</li>
     *   <li>carte et PayPal : 400 {@code PAYMENT_METHOD_NOT_ACCEPTED}, même quand Stripe est configuré — une
     *       carte s'enregistre chez Stripe pour le client Stripe DU locataire, qui n'existe pas encore, et par
     *       Stripe.js dans la console (ADR 0038 §4) : son numéro ne passe jamais par graal, donc jamais par
     *       un ticket.</li>
     * </ul>
     * Avant le 2026-10-19 : tout moyen autre que l'essai répondait 501 {@code support-subscription-external-payment}
     * (le brouillon du legacy, {@code changePaymentMethodToExternalPaymentMethod}, n'avait jamais été écrit).
     */
    private Mono<PaymentMethod> getOrChangePaymentMethod(SubscriptionDetails d, graal.systems.support.SignatureEvidence evidence, Instant now) {
        // Un abonnement sans moyen de paiement sortait en NPE, donc 500 (2026-10-06) : 400 qui nomme le champ.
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
        return Mono.just(e.getPaymentMethod());
    }

    @Override
    public Mono<Ticket> updateTicket(Tenant tenant, Ticket oldTicket, Ticket newTicket) {
        return asTenantAdministrator(tenant, Mono.defer(() -> {
            Instant now = this.instantFactory.now();
            newTicket.setUpdated(now);
            // Un PATCH qui pose un mot de passe en clair ne l'écrit pas en clair non plus.
            if (newTicket.getDetails() instanceof SubscriptionDetails d) {
                graal.systems.support.SubscriptionTicketSecrets.sealPassword(this.secrets, d.getContact());
            }
            return this.ticketRepositoryAdapter.updateTicket(tenant, newTicket);
        }));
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
     * Balayage des écritures (2026-10-03) : AUCUN contrôle de droit — tout utilisateur du locataire, même
     * sans affectation, modifiait et supprimait les tickets de support de tout le locataire (la création reste ouverte : route publique). Désormais {@code /tenant/admin} sur le locataire (le Tenant Administrator).
     */
    private <T> Mono<T> asTenantAdministrator(Tenant tenant, Mono<T> work) {
        return this.rbacService.doIfPermission(tenant, graal.systems.security.rbac.CommonActions.TENANT, tenant.getId(),
                graal.systems.security.rbac.CommonActions.TENANT_ADMIN, work);
    }
}

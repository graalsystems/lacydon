package graal.systems.support.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2026 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.support.SignupInvitation;
import graal.systems.support.Ticket;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * L'inscription est SUR INVITATION (décision D9 de Vincent, 2026-11-15) : un visiteur ne crée plus de
 * locataire seul. Trois gestes, tous gardés ici.
 */
public interface SignupGateInputPort {

    /** Code stable de la fonction coupée : 501 {@code feature_disabled} quand aucune clé d'invitation n'est posée. */
    String FEATURE = "signup-invitation";

    /**
     * {@code POST /tickets} : une demande d'abonnement ({@code SubscriptionDetails}) n'est admise que si l'appelant
     * est administrateur de la plateforme OU présente une invitation valide pour l'adresse du contact. Un ticket
     * d'un autre type passe. Sans clé configurée : l'inscription est fermée (401/403 {@code UNAUTHORIZED}).
     */
    Mono<Void> admit(Ticket ticket, String invitation);

    /** Exécuter une action d'un ticket (créer le locataire de l'abonnement) : administrateur de la plateforme seul. */
    Mono<Void> requireOperator();

    /** Émettre une invitation pour une adresse : administrateur de la plateforme seul ; 501 sans clé configurée. */
    Mono<SignupInvitation> invite(String email, Duration validity);
}

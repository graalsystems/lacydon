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
 * Signup is BY INVITATION (Vincent's decision D9, 2026-11-15): a visitor no longer creates a
 * tenant on their own. Three actions, all guarded here.
 */
public interface SignupGateInputPort {

    /** Stable code of the feature being off: 501 {@code feature_disabled} when no invitation key is set. */
    String FEATURE = "signup-invitation";

    /**
     * {@code POST /tickets}: a subscription request ({@code SubscriptionDetails}) is only admitted if the caller
     * is a platform administrator OR presents a valid invitation for the contact's address. A ticket
     * of another type passes. Without a configured key: signup is closed (401/403 {@code UNAUTHORIZED}).
     */
    Mono<Void> admit(Ticket ticket, String invitation);

    /** Executing a ticket action (creating the subscription's tenant): platform administrator only. */
    Mono<Void> requireOperator();

    /** Issuing an invitation for an address: platform administrator only; 501 without a configured key. */
    Mono<SignupInvitation> invite(String email, Duration validity);
}

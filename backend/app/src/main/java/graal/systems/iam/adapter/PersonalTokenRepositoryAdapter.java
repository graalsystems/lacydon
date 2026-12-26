/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

package graal.systems.iam.adapter;

import graal.systems.core.Tenant;
import graal.systems.iam.PersonalToken;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

/** {@code s_iam.personal_token} (ADR 0138). Every operation is bounded to one tenant. */
public interface PersonalTokenRepositoryAdapter {

    /**
     * Writes the token if its owner still exists and holds fewer than {@code maxLiving} usable ones. Atomic for one
     * owner: two concurrent creations cannot both take the last place. {@code false}: nothing was written.
     */
    Mono<Boolean> createIfFewer(PersonalToken token, int maxLiving);

    Mono<PersonalToken> find(Tenant tenant, String tokenId);

    /** The tokens of one person, the usable ones first, then by creation, newest first; bounded. */
    Flux<PersonalToken> findOfUser(Tenant tenant, String userId, Instant now);

    /** A revocation already there is kept, with its author. */
    Mono<Void> revoke(Tenant tenant, String userId, String tokenId, Instant now, String revokedBy);

    /** Writes the last use unless one was written since {@code notAfter}. */
    Mono<Void> touch(Tenant tenant, String tokenId, Instant now, Instant notAfter);
}

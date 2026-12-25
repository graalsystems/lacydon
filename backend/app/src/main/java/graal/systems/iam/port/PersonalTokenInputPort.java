/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

package graal.systems.iam.port;

import graal.systems.core.Tenant;
import graal.systems.iam.NewPersonalToken;
import graal.systems.iam.PersonalTokenView;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Personal tokens (ADR 0138): for a tool that only knows a user name and a password. A token opens the doors it was
 * created for, and is never a way to call the API. The operations of the API answer 501 {@code feature_disabled} when
 * the feature is off.
 */
public interface PersonalTokenInputPort {

    /**
     * The person a presented token stands for, if it is valid at this instant and was created for this scope. Any other
     * case: empty, and nothing says which.
     */
    Mono<TokenHolder> authenticate(String presented, String scope);

    /** For a person signed in through the browser only; the body is read after that is checked. */
    Mono<PersonalTokenView> create(Tenant tenant, Mono<NewPersonalToken> request);

    Flux<PersonalTokenView> findOwn(Tenant tenant);

    Mono<Void> revokeOwn(Tenant tenant, String tokenId);

    /** Names and dates; {@code /tenant/admin}. */
    Flux<PersonalTokenView> findOfUser(Tenant tenant, String userId);

    Mono<Void> revokeOfUser(Tenant tenant, String userId, String tokenId);

    /**
     * @param authentication what the rest of the platform reads to decide the rights of this person, as if they had signed in
     * @param until          whoever remembers this answer asks again then: the token expires, or its account was last
     *                       checked almost a minute before
     */
    record TokenHolder(Tenant tenant, String userId, String tokenId, org.springframework.security.core.Authentication authentication,
                       java.time.Instant until) {}
}

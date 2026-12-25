package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Mono;

/**
 * Who presents a password to the SQL endpoint for BI tools (ADR 0139). Implemented by the personal tokens; without an
 * implementation the endpoint does not start.
 */
public interface SqlEndpointAuthenticator {

    /** The person this password stands for, or nothing: unknown, expired, revoked, of a disabled account, made for something else. */
    Mono<Caller> authenticate(String password);

    /** @param until when this answer is worth nothing any more: whoever remembers it asks again then, or before */
    record Caller(graal.systems.core.Tenant tenant, String userId, org.springframework.security.core.Authentication authentication,
                  java.time.Instant until) {
    }
}

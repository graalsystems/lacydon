package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalAuthentication;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.system.IdempotencyKeys;
import graal.systems.system.StandardErrorCodes;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/** What the handlers of idempotent creations ({@code Idempotency-Key}) share. */
final class IdempotentHandling {

    private IdempotentHandling() {
    }

    /**
     * The caller under which the key is reserved: the identity RBAC checks (user, or {@code azp} of a machine
     * token).
     */
    static Mono<String> principal() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .map(IdempotentHandling::principalOf)
                // Never empty on an authenticated route (the security chain refuses anonymous before the handler);
                // the fallback only keeps a context without security (handler test) from answering 404.
                .defaultIfEmpty(ANONYMOUS);
    }

    static final String ANONYMOUS = "anonymous";

    static String principalOf(Authentication authentication) {
        if (authentication instanceof InternalAuthentication internal) {
            String id = AbstractRbacService.principalIdOf(internal);
            if (id != null) {
                return id;
            }
        }
        return authentication.getName();
    }

    /** 409 {@code IDEMPOTENCY_KEY_IN_PROGRESS}: the first request of this key is still executing. */
    static Mono<ServerResponse> inProgress(int retryAfterSeconds) {
        return ServerResponse.status(HttpStatus.CONFLICT)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds))
                .contentType(Constants.DATA_ERROR)
                .bodyValue(StandardErrorCodes.IDEMPOTENCY_KEY_IN_PROGRESS.getError(retryAfterSeconds));
    }

    /** The header of a replay: the returned resource already existed. */
    static ServerResponse.BodyBuilder replayed(ServerResponse.BodyBuilder builder) {
        return builder.header(IdempotencyKeys.REPLAYED_HEADER, "true");
    }
}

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

/** Ce que les handlers des créations idempotentes ({@code Idempotency-Key}) partagent. */
final class IdempotentHandling {

    private IdempotentHandling() {
    }

    /** L'appelant sous lequel la clé est réservée : l'identité que le RBAC vérifie (utilisateur, ou {@code azp} d'un jeton machine). */
    static Mono<String> principal() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .map(IdempotentHandling::principalOf)
                // Jamais vide sur une route authentifiée (la chaîne de sécurité refuse l'anonyme avant le handler) ;
                // le repli garde seulement un contexte sans sécurité (test de handler) de répondre 404.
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

    /** 409 {@code IDEMPOTENCY_KEY_IN_PROGRESS} : la première requête de cette clé s'exécute encore. */
    static Mono<ServerResponse> inProgress(int retryAfterSeconds) {
        return ServerResponse.status(HttpStatus.CONFLICT)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds))
                .contentType(Constants.DATA_ERROR)
                .bodyValue(StandardErrorCodes.IDEMPOTENCY_KEY_IN_PROGRESS.getError(retryAfterSeconds));
    }

    /** L'en-tête d'un rejeu : la ressource rendue existait déjà. */
    static ServerResponse.BodyBuilder replayed(ServerResponse.BodyBuilder builder) {
        return builder.header(IdempotencyKeys.REPLAYED_HEADER, "true");
    }
}

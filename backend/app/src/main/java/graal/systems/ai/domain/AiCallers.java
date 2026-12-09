package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.SharedErrorCodes;
import graal.systems.security.rbac.AbstractRbacService;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Locale;

/** L'appelant courant, lu dans le contexte de sécurité Reactor. */
public final class AiCallers {

    private AiCallers() {
    }

    public static Mono<InternalAuthentication> current() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .cast(InternalAuthentication.class)
                .switchIfEmpty(Mono.error(() -> SharedErrorCodes.G_UNAUTHORIZED.wrapAsException()));
    }

    /** Vrai si l'authentification vient d'une clé de projet de la passerelle (et non d'un jeton graal). */
    public static boolean isLlmKey(InternalAuthentication authentication) {
        return authentication != null && authentication.getPrincipal() instanceof Jwt jwt
                && LlmKeys.ISSUER.equals(jwt.getClaimAsString("iss"));
    }

    public static String keyIdOf(InternalAuthentication authentication) {
        return authentication.getPrincipal() instanceof Jwt jwt ? jwt.getClaimAsString(LlmKeys.KEY_CLAIM) : null;
    }

    public static String keyProjectOf(InternalAuthentication authentication) {
        return authentication.getPrincipal() instanceof Jwt jwt ? jwt.getClaimAsString(LlmKeys.PROJECT_CLAIM) : null;
    }

    /** {@code user}, {@code client} ou {@code llm-key}. */
    public static String principalType(InternalAuthentication authentication) {
        if (isLlmKey(authentication)) {
            return "llm-key";
        }
        return authentication.getType().toString().toLowerCase(Locale.ROOT);
    }

    public static String principalId(InternalAuthentication authentication) {
        if (isLlmKey(authentication)) {
            return keyIdOf(authentication);
        }
        return AbstractRbacService.principalIdOf(authentication);
    }

    /** Vrai pour un utilisateur humain de la console (pas un jeton machine, pas une clé). */
    public static boolean isHumanUser(InternalAuthentication authentication) {
        return AuthenticationType.USER.equals(authentication.getType()) && authentication.getUser() != null
                && authentication.getUser().getId() != null;
    }

    /** L'instant de la dernière authentification interactive ({@code auth_time}), s'il est porté. */
    public static Instant authTime(InternalAuthentication authentication) {
        if (authentication.getPrincipal() instanceof Jwt jwt) {
            Object value = jwt.getClaims().get("auth_time");
            if (value instanceof Instant instant) {
                return instant;
            }
            if (value instanceof Number number) {
                return Instant.ofEpochSecond(number.longValue());
            }
            if (value instanceof String text && !text.isBlank()) {
                try {
                    return Instant.ofEpochSecond(Long.parseLong(text.trim()));
                } catch (NumberFormatException e) {
                    return null;
                }
            }
        }
        return null;
    }
}

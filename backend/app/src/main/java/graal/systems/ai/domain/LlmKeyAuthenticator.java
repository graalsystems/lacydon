package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.adapter.LlmRepositoryAdapter;
import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * Authentifie une clé de projet de la passerelle ({@code Authorization: Bearer gk1.…}), et SEULEMENT
 * sous {@code /api/v1/llm/v1/} : la chaîne de sécurité ne la lui présente que là (ADR 0080 §2), comme
 * un jeton de run sous {@code /iceberg/} (ADR 0029).
 *
 * <p>Une clé est acceptée si son locataire est celui de la requête, si son secret correspond à
 * l'empreinte gardée (comparaison en temps constant), et si elle n'est ni révoquée ni expirée — relu
 * en base à CHAQUE requête : une révocation vaut à la requête suivante. L'authentification produite
 * est un jeton {@code CLIENT} d'un émetteur propre ({@link LlmKeys#ISSUER}) : jamais celui d'un realm,
 * donc jamais un jeton de plateforme, et sans aucune affectation — la clé ne donne accès qu'à la
 * passerelle, au compte de son projet.</p>
 */
@Slf4j
@Component
public class LlmKeyAuthenticator {

    private final LlmRepositoryAdapter repository;
    private final Clock clock;

    @Autowired
    public LlmKeyAuthenticator(LlmRepositoryAdapter repository) {
        this(repository, Clock.systemUTC());
    }

    LlmKeyAuthenticator(LlmRepositoryAdapter repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    /** @param tenantId le locataire de la requête ({@code X-Tenant}, posé d'après la clé avant la chaîne) */
    public Mono<Authentication> authenticate(String tenantId, String token) {
        LlmKeys.Parsed parsed = LlmKeys.parse(token).orElse(null);
        if (parsed == null) {
            return Mono.error(new BadCredentialsException("Clé de passerelle illisible"));
        }
        if (!parsed.tenantId().equals(tenantId)) {
            return Mono.error(new BadCredentialsException("Clé de passerelle d'un autre locataire"));
        }
        Instant now = this.clock.instant();
        return this.repository.findKey(parsed.tenantId(), parsed.keyId())
                .filter(key -> LlmKeys.matches(parsed.secret(), key.secretHash()))
                .filter(key -> key.usableAt(now))
                .switchIfEmpty(Mono.error(() -> new BadCredentialsException("Clé de passerelle inconnue, révoquée ou expirée")))
                .map(key -> (Authentication) authenticationOf(key.tenantId(), key.id(), key.projectId(), token, now));
    }

    static InternalAuthentication authenticationOf(String tenantId, String keyId, String projectId, String token, Instant now) {
        Jwt jwt = Jwt.withTokenValue(token)
                .header("alg", "none")
                .issuer(LlmKeys.ISSUER)
                .subject("llm-key:" + keyId)
                .claim("azp", "llm-key:" + keyId)
                .claim(LlmKeys.KEY_CLAIM, keyId)
                .claim(LlmKeys.PROJECT_CLAIM, projectId)
                .issuedAt(now)
                .expiresAt(now.plusSeconds(60))
                .build();
        return new InternalAuthentication(tenantId, AuthenticationType.CLIENT, null, jwt, List.of(), false, null);
    }
}

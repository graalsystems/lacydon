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
 * Authenticates a gateway project key ({@code Authorization: Bearer gk1.…}), and ONLY
 * under {@code /api/v1/llm/v1/}: the security chain only presents it there (ADR 0080 §2), like
 * a run token under {@code /iceberg/} (ADR 0029).
 *
 * <p>A key is accepted if its tenant is that of the request, if its secret matches
 * the stored digest (constant-time comparison), and if it is neither revoked nor expired — re-read
 * from the database on EVERY request: a revocation applies to the next request. The authentication produced
 * is a {@code CLIENT} token from its own issuer ({@link LlmKeys#ISSUER}): never that of a realm,
 * hence never a platform token, and without any assignment — the key only gives access to the
 * gateway, on behalf of its project.</p>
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

    /** @param tenantId the tenant of the request ({@code X-Tenant}, set from the key before the chain) */
    public Mono<Authentication> authenticate(String tenantId, String token) {
        LlmKeys.Parsed parsed = LlmKeys.parse(token).orElse(null);
        if (parsed == null) {
            return Mono.error(new BadCredentialsException("Unreadable gateway key"));
        }
        if (!parsed.tenantId().equals(tenantId)) {
            return Mono.error(new BadCredentialsException("Gateway key belongs to another tenant"));
        }
        Instant now = this.clock.instant();
        return this.repository.findKey(parsed.tenantId(), parsed.keyId())
                .filter(key -> LlmKeys.matches(parsed.secret(), key.secretHash()))
                .filter(key -> key.usableAt(now))
                .switchIfEmpty(Mono.error(() -> new BadCredentialsException("Unknown, revoked or expired gateway key")))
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

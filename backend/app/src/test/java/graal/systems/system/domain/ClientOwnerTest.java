package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 LAYER4
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.InternalException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Security review of 2026-09-29, item 5: a CLIENT token that creates a job or a run must name itself
 * {@code owner} ({@code azp}) — it is on {@code ("client", owner)} that the {@code job-owner} role is set.
 * Used by {@code JobManager.createJob} and {@code createRun}.
 */
class ClientOwnerTest {

    @Test
    @DisplayName("owner = the caller's azp: accepted")
    void theCallerItselfIsAccepted() {
        assertThat(JobManager.<Object>checkClientOwner(client("agent-mcp"), "agent-mcp")).isNull();
    }

    @Test
    @DisplayName("missing owner: 400 MISSING_OWNER")
    void aMissingOwnerIs400() {
        StepVerifier.create(JobManager.<Object>checkClientOwner(client("agent-mcp"), " "))
                .verifyErrorSatisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("MISSING_OWNER"));
    }

    @Test
    @DisplayName("owner = another principal (another client, a user): 400 INVALID_OWNER")
    void anotherPrincipalIs400() {
        for (String other : new String[]{"agent-concurrent", "00000000-0000-4000-8000-000000000001", "AGENT-MCP"}) {
            Mono<Object> refused = JobManager.checkClientOwner(client("agent-mcp"), other);
            assertThat(refused).as(other).isNotNull();
            StepVerifier.create(refused)
                    .verifyErrorSatisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("INVALID_OWNER"));
        }
    }

    private static InternalAuthentication client(String azp) {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "RS256")
                .issuer("http://localhost:8089/realms/energie-demo").subject("service-account-" + azp)
                .claim("azp", azp).claim("user", "u-createur")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build();
        return new InternalAuthentication("energie-demo", AuthenticationType.CLIENT, null, jwt, null, false, null);
    }
}

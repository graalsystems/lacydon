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
 * Revue securite du 2026-09-29, point 5 : un jeton CLIENT qui cree un job ou un run doit se nommer
 * lui-meme {@code owner} ({@code azp}) — c'est sur {@code ("client", owner)} que le role
 * {@code job-owner} est pose. Utilise par {@code JobManager.createJob} et {@code createRun}.
 */
class ClientOwnerTest {

    @Test
    @DisplayName("owner = azp de l'appelant : accepte")
    void theCallerItselfIsAccepted() {
        assertThat(JobManager.<Object>checkClientOwner(client("agent-mcp"), "agent-mcp")).isNull();
    }

    @Test
    @DisplayName("owner absent : 400 MISSING_OWNER")
    void aMissingOwnerIs400() {
        StepVerifier.create(JobManager.<Object>checkClientOwner(client("agent-mcp"), " "))
                .verifyErrorSatisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("MISSING_OWNER"));
    }

    @Test
    @DisplayName("owner = un autre principal (un autre client, un utilisateur) : 400 INVALID_OWNER")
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

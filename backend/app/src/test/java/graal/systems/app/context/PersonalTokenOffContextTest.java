/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

package graal.systems.app.context;

import graal.systems.iam.PersonalToken;
import graal.systems.iam.adapter.PersonalTokenRepositoryAdapter;
import graal.systems.iam.port.PersonalTokenInputPort;
import graal.systems.system.adapter.SqlEndpointAuthenticator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR 0138, off by default: 501 {@code feature_disabled} on every route, and a token that is in the database is nothing. */
class PersonalTokenOffContextTest extends FullContextTest {

    @Autowired
    PersonalTokenRepositoryAdapter repository;

    @Autowired
    PersonalTokenInputPort tokens;

    @Autowired
    ObjectProvider<SqlEndpointAuthenticator> sql;

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_iam.personal_token");
    }

    @Test
    @DisplayName("the five operations answer 501 feature_disabled, and no token is accepted")
    void off() throws Exception {
        FullContext.seedTwoTenants();
        String secret = "s".repeat(43);
        Instant now = Instant.now();
        assertThat(this.repository.createIfFewer(new PersonalToken(FullContext.TENANT_A, "i".repeat(16), "c7-user-a", "sub-a", "t",
                Set.of("lake:query"), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(secret.getBytes(StandardCharsets.UTF_8))), "ssss", now, now.plusSeconds(600), null, null, null), 10).block()).isTrue();
        assertThat(this.tokens.authenticate("gp1." + FullContext.TENANT_A + "." + "i".repeat(16) + "." + secret, "lake:query")
                .blockOptional()).isEmpty();
        // Hence no SQL endpoint either: it does not start without somebody to ask.
        assertThat(this.sql.getIfAvailable()).isNull();

        String[][] operations = {{"GET", "/api/v1/me/tokens"}, {"POST", "/api/v1/me/tokens"}, {"DELETE", "/api/v1/me/tokens/x"},
                {"GET", "/api/v1/users/c7-user-a/tokens"}, {"DELETE", "/api/v1/users/c7-user-a/tokens/x"}};
        for (String[] operation : operations) {
            var spec = this.client.method(HttpMethod.valueOf(operation[0])).uri(operation[1])
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                    .header("X-Tenant", FullContext.TENANT_A);
            var answer = (operation[0].equals("POST")
                    ? spec.contentType(MediaType.APPLICATION_JSON).bodyValue("{\"name\":\"t\",\"scopes\":[\"lake:query\"]}") : spec)
                    .exchange().expectBody(String.class).returnResult();
            assertThat(answer.getStatus().value()).as("%s %s: %s", operation[0], operation[1], answer.getResponseBody()).isEqualTo(501);
            assertThat(answer.getResponseBody()).contains("feature_disabled");
        }
    }
}

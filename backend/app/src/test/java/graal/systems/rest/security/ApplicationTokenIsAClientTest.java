package graal.systems.rest.security;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 LAYER4
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * R2.1 (review of 2026-09-28): the {@code user} claim no longer turns a client token into a
 * user. It is what made an Application inherit its creator's permissions.
 */
class ApplicationTokenIsAClientTest {

    private static final String UI = "graal-ui";

    @Test
    @DisplayName("an Application token carrying the user claim is a CLIENT")
    void anApplicationTokenWithAUserClaimIsAClient() {
        assertThat(TenantBasedReactiveAuthenticationManagerResolver.authenticationTypeOf(jwt("app-1", "u-42"), UI))
                .isEqualTo(AuthenticationType.CLIENT);
    }

    @Test
    @DisplayName("a console token remains a USER; a client without a claim remains a CLIENT")
    void theConsoleStaysAUser() {
        assertThat(TenantBasedReactiveAuthenticationManagerResolver.authenticationTypeOf(jwt(UI, null), UI))
                .isEqualTo(AuthenticationType.USER);
        assertThat(TenantBasedReactiveAuthenticationManagerResolver.authenticationTypeOf(jwt("agent-mcp", null), UI))
                .isEqualTo(AuthenticationType.CLIENT);
    }

    @Test
    @DisplayName("review of 2026-09-29: the comparison with the console's azp is exact (GRAAL-UI is not graal-ui)")
    void theConsoleClientIdIsComparedExactly() {
        assertThat(TenantBasedReactiveAuthenticationManagerResolver.authenticationTypeOf(jwt("GRAAL-UI", null), UI))
                .isEqualTo(AuthenticationType.CLIENT);
        assertThat(TenantBasedReactiveAuthenticationManagerResolver.authenticationTypeOf(jwt("Graal-Ui", "u-1"), UI))
                .isEqualTo(AuthenticationType.CLIENT);
    }

    @Test
    @DisplayName("lot KG2b: the CLI client is a USER on the KDC me/* routes only, a CLIENT everywhere else")
    void theCliIsAUserOnTheKerberosMeRoutesOnly() {
        assertThat(TenantBasedReactiveAuthenticationManagerResolver.authenticationTypeOf(jwt("graal-cli", null), UI, "graal-cli"))
                .isEqualTo(AuthenticationType.USER);
        assertThat(TenantBasedReactiveAuthenticationManagerResolver.authenticationTypeOf(jwt("graal-cli", null), UI))
                .isEqualTo(AuthenticationType.CLIENT);
        assertThat(TenantBasedReactiveAuthenticationManagerResolver.authenticationTypeOf(jwt("GRAAL-CLI", null), UI, "graal-cli"))
                .isEqualTo(AuthenticationType.CLIENT);
        assertThat(TenantBasedReactiveAuthenticationManagerResolver.authenticationTypeOf(jwt("graal-agent", null), UI, "graal-cli"))
                .isEqualTo(AuthenticationType.CLIENT);
        assertThat(TenantBasedReactiveAuthenticationManagerResolver.authenticationTypeOf(jwt("", null), UI, ""))
                .isEqualTo(AuthenticationType.CLIENT);

        for (String ok : List.of("/api/v1/kerberos/kdc/me/certificate", "/api/v1/kerberos/kdc/me/client-config")) {
            assertThat(TenantBasedReactiveAuthenticationManagerResolver.isCliPath(exchange(ok))).as(ok).isTrue();
        }
        for (String refused : List.of("/api/v1/kerberos/kdc", "/api/v1/kerberos/kdc/principals", "/api/v1/kerberos/kdc/me/certificate/",
                "/api/v1/kerberos/kdc/me/../principals", "/api/v1/kerberos/kdc/me/%63ertificate",
                "/api/v1/projects", "/api/v1/kerberos/kdc/me/certificate;x=1")) {
            assertThat(TenantBasedReactiveAuthenticationManagerResolver.isCliPath(exchange(refused))).as(refused).isFalse();
        }
    }

    private static org.springframework.web.server.ServerWebExchange exchange(String rawPath) {
        return org.springframework.mock.web.server.MockServerWebExchange.from(
                org.springframework.mock.http.server.reactive.MockServerHttpRequest.post("http://api.graal.test" + rawPath).build());
    }

    private static Jwt jwt(String azp, String user) {
        Jwt.Builder builder = Jwt.withTokenValue("t").header("alg", "RS256")
                .issuer("http://localhost:8089/realms/energie-demo").subject("s").claim("azp", azp)
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60));
        if (user != null) {
            builder.claim("user", user);
        }
        return builder.build();
    }
}

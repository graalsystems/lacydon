// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.testing;

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.client.reactive.ClientHttpConnector;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.test.web.reactive.server.WebTestClientConfigurer;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;

import java.util.concurrent.atomic.AtomicReference;

/**
 * The caller of a handler test against a REAL server ({@code RANDOM_PORT}).
 *
 * <p>{@code SecurityMockServerConfigurers.mockAuthentication} only applies to a client bound to the
 * application ({@code bindToApplicationContext}): against a server, it raises "Cannot apply
 * Spring Security Test Support to null WebHttpHandlerBuilder". And with no caller at all, the
 * handlers' {@code isAdmin()} is an EMPTY Mono — the handler then returns an empty response, 200
 * without Content-Type. This filter puts the authentication in the reactive context, server side:
 * a NON-admin user by default, or that of a {@code mutateWith(TestAuthentication.as(…))},
 * for the next request only.</p>
 *
 * <p>To import: {@code @Import(TestAuthentication.class)}.</p>
 */
@TestConfiguration
public class TestAuthentication {

    private static final AtomicReference<Authentication> NEXT = new AtomicReference<>();

    /** A user of the tenant, outside the admin realm. */
    public static Authentication user(String tenantId) {
        return new InternalAuthentication(tenantId, AuthenticationType.USER, null, jwt("http://host/realms/" + tenantId), null, false, "");
    }

    public static Jwt jwt(String issuer) {
        return Jwt.withTokenValue("test").header("alg", "none").issuer(issuer).subject("test").build();
    }

    /** The caller of this client's NEXT request. */
    public static WebTestClientConfigurer as(Authentication authentication) {
        return new WebTestClientConfigurer() {
            @Override
            public void afterConfigurerAdded(WebTestClient.Builder builder, WebHttpHandlerBuilder httpHandlerBuilder, ClientHttpConnector connector) {
                NEXT.set(authentication);
            }
        };
    }

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    WebFilter testAuthenticationWebFilter() {
        return (exchange, chain) -> {
            Authentication next = NEXT.getAndSet(null);
            Authentication authentication = next != null ? next : user("tenant");
            return chain.filter(exchange).contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication));
        };
    }
}

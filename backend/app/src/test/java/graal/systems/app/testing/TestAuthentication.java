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
 * L'appelant d'un test de handler contre un VRAI serveur ({@code RANDOM_PORT}).
 *
 * <p>{@code SecurityMockServerConfigurers.mockAuthentication} ne s'applique qu'à un client lié à
 * l'application ({@code bindToApplicationContext}) : contre un serveur, il lève « Cannot apply
 * Spring Security Test Support to null WebHttpHandlerBuilder ». Et sans appelant du tout, le
 * {@code isAdmin()} des handlers est un Mono VIDE — le handler rend alors une réponse vide, 200
 * sans Content-Type. Ce filtre pose l'authentification dans le contexte réactif, côté serveur :
 * un utilisateur NON admin par défaut, ou celle d'un {@code mutateWith(TestAuthentication.as(…))},
 * pour la requête suivante seulement.</p>
 *
 * <p>À importer : {@code @Import(TestAuthentication.class)}.</p>
 */
@TestConfiguration
public class TestAuthentication {

    private static final AtomicReference<Authentication> NEXT = new AtomicReference<>();

    /** Un utilisateur du locataire, hors realm admin. */
    public static Authentication user(String tenantId) {
        return new InternalAuthentication(tenantId, AuthenticationType.USER, null, jwt("http://host/realms/" + tenantId), null, false, "");
    }

    public static Jwt jwt(String issuer) {
        return Jwt.withTokenValue("test").header("alg", "none").issuer(issuer).subject("test").build();
    }

    /** L'appelant de la PROCHAINE requête de ce client. */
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

// SPDX-License-Identifier: Apache-2.0
package graal.systems.rest.security;

import graal.systems.core.AuthenticationType;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import reactor.util.function.Tuple2;

import java.time.Instant;
import java.util.function.Function;

/**
 * Prod, 2026-11-01 19:36:59Z : un {@code Mono} vide du resolveur ou du gestionnaire fait lever a
 * {@code AuthenticationWebFilter} un {@code IllegalStateException: No provider found for
 * BearerTokenAuthenticationToken} (500). Chaque vide doit etre une {@code AuthenticationException} (401).
 */
class EmptyResolutionIsAnAuthenticationFailureTest {

    private static TenantBasedReactiveAuthenticationManagerResolver resolver(
            Function<String, Mono<Tenant>> tenants,
            Function<Tuple2<Tenant, String>, Mono<User>> users) {
        return new TenantBasedReactiveAuthenticationManagerResolver(
                tenants, users, users, e -> Mono.just(false), Mono::just);
    }

    private static MockServerWebExchange exchange(String authorization) {
        MockServerHttpRequest.BaseBuilder<?> b = MockServerHttpRequest.get("/api/v1/infrastructures")
                .header("X-Tenant", "graal-admin");
        if (authorization != null) {
            b.header(HttpHeaders.AUTHORIZATION, authorization);
        }
        return MockServerWebExchange.from(b);
    }

    private static Authentication bearer() {
        return new BearerTokenAuthenticationToken("jeton-bidon");
    }

    @Test
    @DisplayName("un locataire inconnu : le resolveur echoue en BadCredentialsException, il ne se termine pas vide")
    void anUnknownTenantIsRefused() {
        var r = resolver(id -> Mono.empty(), t -> Mono.empty());

        StepVerifier.create(r.resolve(exchange("Bearer jeton-bidon")))
                .expectError(BadCredentialsException.class).verify();
    }

    @Test
    @DisplayName("la branche HMAC avec un locataire inconnu est refusee de la meme facon")
    void anUnknownTenantOnTheHmacBranchIsRefused() {
        var r = resolver(id -> Mono.empty(), t -> Mono.empty());

        StepVerifier.create(r.resolve(exchange("GRAAL-HMAC-SHA256 abc")))
                .expectError(BadCredentialsException.class).verify();
    }

    @Test
    @DisplayName("sans en-tete Authorization : refus, pas de NullPointerException")
    void aMissingAuthorizationHeaderIsRefused() {
        var r = resolver(id -> Mono.just(new Tenant()), t -> Mono.empty());

        StepVerifier.create(r.resolve(exchange(null)))
                .expectError(BadCredentialsException.class).verify();
    }

    @Test
    @DisplayName("un gestionnaire qui se termine vide devient un refus")
    void anEmptyManagerIsRefused() {
        var r = new TenantBasedReactiveAuthenticationManagerResolver(
                id -> Mono.just(new Tenant()), t -> Mono.empty(), t -> Mono.empty(),
                e -> Mono.just(false), a -> Mono.empty());

        StepVerifier.create(r.resolve(exchange("GRAAL-HMAC-SHA256 abc")).flatMap(m -> m.authenticate(bearer())))
                .expectError(BadCredentialsException.class).verify();
    }

    @Test
    @DisplayName("utilisateur introuvable (id distant) : BadCredentialsException, pas un vide")
    void aUserNotFoundByRemoteIdIsRefused() {
        var r = resolver(id -> Mono.just(new Tenant()), t -> Mono.empty());
        var manager = new TenantReactiveAuthenticationManager(new Tenant(), null);

        StepVerifier.create(r.getInternalAuthenticationForUser(manager, null, "graal-admin",
                        AuthenticationType.USER, jwt(), "sub-inconnu"))
                .expectError(BadCredentialsException.class).verify();
    }

    @Test
    @DisplayName("utilisateur introuvable (id interne) : BadCredentialsException")
    void aUserNotFoundByInternalIdIsRefused() {
        var r = resolver(id -> Mono.just(new Tenant()), t -> Mono.empty());
        var manager = new TenantReactiveAuthenticationManager(new Tenant(), null);

        StepVerifier.create(r.getInternalAuthenticationForUser(manager, "u-1", "graal-admin",
                        AuthenticationType.USER, jwt(), "sub"))
                .expectError(BadCredentialsException.class).verify();
    }

    @Test
    @DisplayName("administrateur plateforme introuvable, ou locataire plateforme absent : BadCredentialsException")
    void anUnknownPlatformAdministratorIsRefused() {
        var noUser = resolver(id -> Mono.just(new Tenant()), t -> Mono.empty());
        StepVerifier.create(noUser.getInternalAuthenticationForAdmin("sub", "graal-admin", AuthenticationType.USER, jwt()))
                .expectError(BadCredentialsException.class).verify();

        var noTenant = resolver(id -> Mono.empty(), t -> Mono.empty());
        StepVerifier.create(noTenant.getInternalAuthenticationForAdmin("sub", "graal-admin", AuthenticationType.USER, jwt()))
                .expectError(BadCredentialsException.class).verify();
    }

    private static Jwt jwt() {
        return Jwt.withTokenValue("t").header("alg", "RS256").claim("sub", "s")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build();
    }
}

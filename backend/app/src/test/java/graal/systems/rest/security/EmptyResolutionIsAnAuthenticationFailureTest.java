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
 * Prod, 2026-11-01 19:36:59Z: an empty {@code Mono} from the resolver or the manager makes
 * {@code AuthenticationWebFilter} throw an {@code IllegalStateException: No provider found for
 * BearerTokenAuthenticationToken} (500). Every empty must be an {@code AuthenticationException} (401).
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
        return new BearerTokenAuthenticationToken("token-bidon");
    }

    @Test
    @DisplayName("an unknown tenant: the resolver fails with BadCredentialsException, it does not complete empty")
    void anUnknownTenantIsRefused() {
        var r = resolver(id -> Mono.empty(), t -> Mono.empty());

        StepVerifier.create(r.resolve(exchange("Bearer token-bidon")))
                .expectError(BadCredentialsException.class).verify();
    }

    @Test
    @DisplayName("the HMAC branch with an unknown tenant is refused the same way")
    void anUnknownTenantOnTheHmacBranchIsRefused() {
        var r = resolver(id -> Mono.empty(), t -> Mono.empty());

        StepVerifier.create(r.resolve(exchange("GRAAL-HMAC-SHA256 abc")))
                .expectError(BadCredentialsException.class).verify();
    }

    @Test
    @DisplayName("without an Authorization header: refusal, no NullPointerException")
    void aMissingAuthorizationHeaderIsRefused() {
        var r = resolver(id -> Mono.just(new Tenant()), t -> Mono.empty());

        StepVerifier.create(r.resolve(exchange(null)))
                .expectError(BadCredentialsException.class).verify();
    }

    @Test
    @DisplayName("a handler that completes empty becomes a refusal")
    void anEmptyManagerIsRefused() {
        var r = new TenantBasedReactiveAuthenticationManagerResolver(
                id -> Mono.just(new Tenant()), t -> Mono.empty(), t -> Mono.empty(),
                e -> Mono.just(false), a -> Mono.empty());

        StepVerifier.create(r.resolve(exchange("GRAAL-HMAC-SHA256 abc")).flatMap(m -> m.authenticate(bearer())))
                .expectError(BadCredentialsException.class).verify();
    }

    @Test
    @DisplayName("user not found (remote id): BadCredentialsException, not an empty result")
    void aUserNotFoundByRemoteIdIsRefused() {
        var r = resolver(id -> Mono.just(new Tenant()), t -> Mono.empty());
        var manager = new TenantReactiveAuthenticationManager(new Tenant(), null);

        StepVerifier.create(r.getInternalAuthenticationForUser(manager, null, "graal-admin",
                        AuthenticationType.USER, jwt(), "sub-unknown"))
                .expectError(BadCredentialsException.class).verify();
    }

    @Test
    @DisplayName("user not found (internal id): BadCredentialsException")
    void aUserNotFoundByInternalIdIsRefused() {
        var r = resolver(id -> Mono.just(new Tenant()), t -> Mono.empty());
        var manager = new TenantReactiveAuthenticationManager(new Tenant(), null);

        StepVerifier.create(r.getInternalAuthenticationForUser(manager, "u-1", "graal-admin",
                        AuthenticationType.USER, jwt(), "sub"))
                .expectError(BadCredentialsException.class).verify();
    }

    @Test
    @DisplayName("platform administrator not found, or platform tenant absent: BadCredentialsException")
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

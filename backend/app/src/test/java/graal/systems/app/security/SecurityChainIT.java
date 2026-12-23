package graal.systems.app.security;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The public routes of {@code graal-api} — and only those.
 *
 * <p>Measured while bringing up the platform on k3d:
 * {@code GET /api/v1/tenants/{id}?attribute=realm} answered <strong>401</strong>, although
 * {@code GraalSecurityConfig.PUBLIC_MATCHER} declares it public. It is the route that the console's
 * login page needs <strong>before</strong> any authentication: without it, nobody
 * can sign in.</p>
 *
 * <p>This test queries the matcher <strong>directly</strong>, without a database or a full Spring
 * context. That is what makes it possible to settle today a question that the k3d report declared
 * "cannot be isolated as long as there is no {@code tenant} table": if the matcher says
 * {@code match}, then the 401 does not come from the declaration of public routes, and one must
 * look elsewhere (the handler, or the absence of a schema).</p>
 */
class SecurityChainIT {

    @Test
    @DisplayName("the public tenant -> realm lookup is indeed recognized as public")
    void theRealmLookupIsPublic() {
        assertThat(isPublic(HttpMethod.GET, "/api/v1/tenants/graal-admin?attribute=realm")).isTrue();
        assertThat(isPublic(HttpMethod.GET, "/api/v1/tenants/energie-demo?attribute=realm")).isTrue();
        // The case of the parameter must not decide access to the login page.
        assertThat(isPublic(HttpMethod.GET, "/api/v1/tenants/graal-admin?attribute=REALM")).isTrue();
    }

    @Test
    @DisplayName("without the parameter, the same route stays authenticated — it is the full record")
    void theFullTenantRecordStaysPrivate() {
        assertThat(isPublic(HttpMethod.GET, "/api/v1/tenants/graal-admin")).isFalse();
        assertThat(isPublic(HttpMethod.GET, "/api/v1/tenants/graal-admin?attribute=metadata")).isFalse();
        assertThat(isPublic(HttpMethod.DELETE, "/api/v1/tenants/graal-admin?attribute=realm")).isFalse();
        assertThat(isPublic(HttpMethod.GET, "/api/v1/tenants?attribute=realm")).isFalse();
    }

    @Test
    @DisplayName("the three other public exceptions, and nothing more")
    void theOtherPublicRoutes() {
        assertThat(isPublic(HttpMethod.POST, "/api/v1/devices")).isTrue();
        assertThat(isPublic(HttpMethod.POST, "/api/v1/tickets")).isTrue();

        assertThat(isPublic(HttpMethod.GET, "/api/v1/devices")).isFalse();
        assertThat(isPublic(HttpMethod.GET, "/api/v1/tickets")).isFalse();
        assertThat(isPublic(HttpMethod.GET, "/api/v1/jobs")).isFalse();
        assertThat(isPublic(HttpMethod.GET, "/api/v1/projects")).isFalse();
        assertThat(isPublic(HttpMethod.GET, "/api/v1/me")).isFalse();
        assertThat(isPublic(HttpMethod.GET, "/api/v1/secrets")).isFalse();
    }

    @Test
    @DisplayName("the HMAC signature is only accepted on the two agent routes")
    void theHmacSignatureIsNarrow() {
        assertThat(matches(GraalSecurityConfig.DEVICE_MATCHER, HttpMethod.GET, "/api/v1/devices/device-1")).isTrue();
        assertThat(matches(GraalSecurityConfig.DEVICE_MATCHER, HttpMethod.PATCH, "/api/v1/devices/device-1")).isTrue();

        assertThat(matches(GraalSecurityConfig.DEVICE_MATCHER, HttpMethod.DELETE, "/api/v1/devices/device-1")).isFalse();
        assertThat(matches(GraalSecurityConfig.DEVICE_MATCHER, HttpMethod.GET, "/api/v1/jobs")).isFalse();
        assertThat(matches(GraalSecurityConfig.DEVICE_MATCHER, HttpMethod.GET, "/api/v1/secrets/secret-1")).isFalse();
    }

    @Test
    @DisplayName("the class that carries the security chain can indeed be registered as a configuration")
    void theSecurityChainIsActuallyRegistered() {
        // In Spring Security 6, @EnableWebFluxSecurity carried @Configuration as a meta-annotation.
        // In 7.1.1 it no longer does (checked with javap). Without an explicit @Configuration, this
        // class is never registered, its springSecurityFilterChain bean does not exist, and
        // Spring Boot provides its default chain — httpBasic, CSRF enabled,
        // anyExchange().authenticated(). Measured on the image, against a real database:
        //   GET /api/v1/tenants/graal-admin?attribute=realm -> 401 WWW-Authenticate: Basic
        //   POST /api/v1/devices                            -> 403 (CSRF)
        // The whole multi-realm security was dead code, and nothing said so.
        assertThat(org.springframework.core.annotation.AnnotationUtils.findAnnotation(
                GraalSecurityConfig.class, org.springframework.context.annotation.Configuration.class))
                .as("GraalSecurityConfig must be a @Configuration, otherwise the chain does not exist")
                .isNotNull();
    }

    private static boolean isPublic(HttpMethod method, String uri) {
        return matches(GraalSecurityConfig.PUBLIC_MATCHER, method, uri);
    }

    private static boolean matches(ServerWebExchangeMatcher matcher, HttpMethod method, String uri) {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.method(method, uri).build());
        return Boolean.TRUE.equals(matcher.matches(exchange).map(ServerWebExchangeMatcher.MatchResult::isMatch).block());
    }
}

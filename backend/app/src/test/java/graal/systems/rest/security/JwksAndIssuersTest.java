package graal.systems.rest.security;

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
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Mono;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The JWKS decoder — step S3 of the plan.
 *
 * <p>Two different URLs bear the same name in an OIDC configuration: the one that
 * <strong>identifies</strong> the issuer (the {@code iss} claim, public, frozen by
 * {@code KC_HOSTNAME}) and the one through which the service <strong>reaches</strong> Keycloak to read
 * its public keys. In a cluster they are not the same: the pod has no reason to go out through
 * the ingress to read a public document of its own platform.</p>
 *
 * <p>This test pins the rule: {@code keycloak.jwks-endpoint} changes the ROUTE, never the accepted
 * issuer — the latter remains valid against {@code keycloak.issuers}.</p>
 */
class JwksAndIssuersTest {

    private static final String PUBLIC_URL = "https://identity.graal.systems";
    private static final String INTERNAL_URL = "http://graal-keycloak.graal.svc.cluster.local:8080";

    @Test
    @DisplayName("without an internal endpoint, the keys are read from the public URL")
    void withoutAnInternalEndpointTheKeysComeFromThePublicUrl() {
        TenantBasedReactiveAuthenticationManagerResolver resolver = resolver(PUBLIC_URL, "");

        assertThat(resolver.jwkSetUri("energie-demo"))
                .isEqualTo(PUBLIC_URL + "/realms/energie-demo/protocol/openid-connect/certs");
    }

    @Test
    @DisplayName("with an internal endpoint, the path changes — and nothing else")
    void withAnInternalEndpointOnlyTheRouteChanges() {
        TenantBasedReactiveAuthenticationManagerResolver resolver = resolver(PUBLIC_URL, INTERNAL_URL);

        assertThat(resolver.jwkSetUri("energie-demo"))
                .isEqualTo(INTERNAL_URL + "/realms/energie-demo/protocol/openid-connect/certs");
    }

    @Test
    @DisplayName("an extra trailing slash does not produce a double slash")
    void trailingSlashesAreTrimmed() {
        assertThat(resolver(PUBLIC_URL + "/", "").jwkSetUri("r")).doesNotContain("//realms");
        assertThat(resolver(PUBLIC_URL, INTERNAL_URL + "//").jwkSetUri("r")).doesNotContain("//realms");
    }

    // --- the issuer, for its part, remains valid against the public list ------------------------

    @Test
    @DisplayName("an issuer outside the list is refused, even if the signature is good")
    void anIssuerOutsideTheListIsRejected() {
        JwtMultiIssuersValidator validator = new JwtMultiIssuersValidator(
                List.of(PUBLIC_URL + "/realms/energie-demo"));

        assertThat(validator.validate(jwt(PUBLIC_URL + "/realms/energie-demo")).hasErrors()).isFalse();
        assertThat(validator.validate(jwt(INTERNAL_URL + "/realms/energie-demo")).hasErrors()).isTrue();
        assertThat(validator.validate(jwt("https://evil.example/realms/energie-demo")).hasErrors()).isTrue();
        // A look-alike prefix is not enough: the comparison is exact.
        assertThat(validator.validate(jwt(PUBLIC_URL + "/realms/energie-demo-evil")).hasErrors()).isTrue();
    }

    @Test
    @DisplayName("the composite decoder routes to the platform realm by the issuer, without trusting it")
    void theCompositeDecoderRoutesOnTheIssuer() {
        StubDecoder admin = new StubDecoder("admin");
        StubDecoder tenant = new StubDecoder("tenant");
        CompositeJwtDecoder decoder = new CompositeJwtDecoder(admin, tenant);

        decoder.decode(signed(PUBLIC_URL + "/realms/admin"));
        assertThat(admin.calls).isEqualTo(1);
        assertThat(tenant.calls).isZero();

        decoder.decode(signed(PUBLIC_URL + "/realms/energie-demo"));
        assertThat(tenant.calls).isEqualTo(1);
    }

    // --- tooling -------------------------------------------------------------------------------

    private static TenantBasedReactiveAuthenticationManagerResolver resolver(String authUrl, String jwks) {
        TenantBasedReactiveAuthenticationManagerResolver resolver =
                new TenantBasedReactiveAuthenticationManagerResolver(
                        id -> Mono.empty(), t -> Mono.empty(), t -> Mono.empty(), e -> Mono.just(false), Mono::just);
        set(resolver, "authUrl", authUrl);
        resolver.setJwksEndpoint(jwks);
        return resolver;
    }

    private static void set(Object target, String field, Object value) {
        try {
            Field f = target.getClass().getDeclaredField(field);
            f.setAccessible(true);
            f.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Jwt jwt(String issuer) {
        return Jwt.withTokenValue("token")
                .header("alg", "RS256")
                .claim("iss", issuer)
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60))
                .build();
    }

    /**
     * A JWT with a bogus signature: that is exactly the point. The composite decoder READS
     * the issuer without verifying it, only to choose which decoder to hand the token to — and
     * it is that decoder that verifies signature, expiration and issuer. An attacker who
     * lied about {@code iss} would only get refused by the other decoder.
     */
    private static String signed(String issuer) {
        String header = base64("{\"alg\":\"RS256\",\"typ\":\"JWT\"}");
        String payload = base64("{\"iss\":\"" + issuer + "\"}");
        return header + "." + payload + "." + base64("signature-bidon");
    }

    private static String base64(String value) {
        return java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static final class StubDecoder implements org.springframework.security.oauth2.jwt.JwtDecoder {
        private final String name;
        private int calls;

        private StubDecoder(String name) {
            this.name = name;
        }

        @Override
        public Jwt decode(String token) {
            this.calls++;
            return Jwt.withTokenValue(token).header("alg", "none").claim("decoder", this.name)
                    .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60))
                    .claims(c -> c.putAll(Map.of())).build();
        }
    }
}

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
 * Le decodeur JWKS — etape S3 du plan.
 *
 * <p>Deux URL differentes portent le meme nom dans une configuration OIDC : celle qui
 * <strong>identifie</strong> l'emetteur (la revendication {@code iss}, publique, figee par
 * {@code KC_HOSTNAME}) et celle par laquelle le service <strong>joint</strong> Keycloak pour lire
 * ses cles publiques. En cluster ce n'est pas la meme : le pod n'a aucune raison de sortir par
 * l'ingress pour lire un document public de sa propre plateforme.</p>
 *
 * <p>Ce test fige la regle : {@code keycloak.jwks-endpoint} change le TRAJET, jamais l'emetteur
 * accepte — celui-la reste valide contre {@code keycloak.issuers}.</p>
 */
class JwksAndIssuersTest {

    private static final String PUBLIC_URL = "https://identity.graal.systems";
    private static final String INTERNAL_URL = "http://graal-keycloak.graal.svc.cluster.local:8080";

    @Test
    @DisplayName("sans endpoint interne, les cles se lisent sur l'URL publique")
    void withoutAnInternalEndpointTheKeysComeFromThePublicUrl() {
        TenantBasedReactiveAuthenticationManagerResolver resolver = resolver(PUBLIC_URL, "");

        assertThat(resolver.jwkSetUri("energie-demo"))
                .isEqualTo(PUBLIC_URL + "/realms/energie-demo/protocol/openid-connect/certs");
    }

    @Test
    @DisplayName("avec un endpoint interne, le trajet change — et rien d'autre")
    void withAnInternalEndpointOnlyTheRouteChanges() {
        TenantBasedReactiveAuthenticationManagerResolver resolver = resolver(PUBLIC_URL, INTERNAL_URL);

        assertThat(resolver.jwkSetUri("energie-demo"))
                .isEqualTo(INTERNAL_URL + "/realms/energie-demo/protocol/openid-connect/certs");
    }

    @Test
    @DisplayName("une barre finale de trop ne produit pas une double barre")
    void trailingSlashesAreTrimmed() {
        assertThat(resolver(PUBLIC_URL + "/", "").jwkSetUri("r")).doesNotContain("//realms");
        assertThat(resolver(PUBLIC_URL, INTERNAL_URL + "//").jwkSetUri("r")).doesNotContain("//realms");
    }

    // --- l'emetteur, lui, reste valide contre la liste publique ---------------------------------

    @Test
    @DisplayName("un emetteur hors liste est refuse, meme si la signature est bonne")
    void anIssuerOutsideTheListIsRejected() {
        JwtMultiIssuersValidator validator = new JwtMultiIssuersValidator(
                List.of(PUBLIC_URL + "/realms/energie-demo"));

        assertThat(validator.validate(jwt(PUBLIC_URL + "/realms/energie-demo")).hasErrors()).isFalse();
        assertThat(validator.validate(jwt(INTERNAL_URL + "/realms/energie-demo")).hasErrors()).isTrue();
        assertThat(validator.validate(jwt("https://evil.example/realms/energie-demo")).hasErrors()).isTrue();
        // Un prefixe qui ressemble ne suffit pas : la comparaison est exacte.
        assertThat(validator.validate(jwt(PUBLIC_URL + "/realms/energie-demo-evil")).hasErrors()).isTrue();
    }

    @Test
    @DisplayName("le decodeur composite route sur le realm plateforme par l'emetteur, sans lui faire confiance")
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

    // --- outillage -------------------------------------------------------------------------------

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
     * Un JWT a la signature bidon : c'est exactement le point. Le decodeur composite LIT
     * l'emetteur sans le verifier, uniquement pour choisir a quel decodeur confier le jeton — et
     * c'est ce decodeur-la qui verifie signature, expiration et emetteur. Un attaquant qui
     * mentirait sur {@code iss} ne ferait que se faire refuser par l'autre decodeur.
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

package graal.systems.app.security;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SignatureAuthenticationToken;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.core.Authentication;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0027 : le jeton d'une requête signée par un appareil emporte tout ce que la signature couvre
 * (méthode, chemin, locataire, date, nonce, empreinte du corps), pour que le domaine vérifie la
 * requête ENTIÈRE et pas une chaîne constante.
 */
class SignedDeviceRequestTest {

    @Test
    @DisplayName("les en-têtes de la requête signée arrivent dans le jeton, et la chaîne canonique les porte")
    void headersReachTheToken() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest
                .patch("/api/v1/devices/device-1")
                .header("Authorization", "GRAAL-HMAC-SHA256 c2lnbmF0dXJl")
                .header("X-Tenant", "graal-admin")
                .header(SignatureAuthenticationToken.DATE_HEADER, "1790000000")
                .header(SignatureAuthenticationToken.NONCE_HEADER, "nonce-0000000000000001")
                .header(SignatureAuthenticationToken.CONTENT_SHA256_HEADER, "ABCDEF")
                .build());

        Authentication authentication = GraalSecurityConfig.signedDeviceRequest(exchange).block();

        assertThat(authentication).isInstanceOf(SignatureAuthenticationToken.class);
        SignatureAuthenticationToken token = (SignatureAuthenticationToken) authentication;
        assertThat(token.getSignature()).isEqualTo("c2lnbmF0dXJl");
        assertThat(token.isComplete()).isTrue();
        assertThat(token.canonicalPayload()).isEqualTo(String.join("\n",
                "GRAAL-DEVICE-V2", "PATCH", "/api/v1/devices/device-1", "graal-admin", "1790000000",
                "nonce-0000000000000001", "abcdef"));
    }

    @Test
    @DisplayName("un GET sans empreinte signe celle d'un corps vide ; une signature vide ne fait pas de jeton")
    void getWithoutBodyAndEmptySignature() {
        MockServerWebExchange get = MockServerWebExchange.from(MockServerHttpRequest
                .get("/api/v1/devices/device-1").header("Authorization", "GRAAL-HMAC-SHA256 c2ln").build());
        SignatureAuthenticationToken token = (SignatureAuthenticationToken) GraalSecurityConfig.signedDeviceRequest(get).block();
        assertThat(token.getContentSha256()).isEqualTo(SignatureAuthenticationToken.EMPTY_BODY_SHA256)
                .isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
        assertThat(token.isComplete()).as("sans date ni nonce : forme du legacy, refusée par le domaine").isFalse();

        MockServerWebExchange empty = MockServerWebExchange.from(MockServerHttpRequest
                .get("/api/v1/devices/device-1").header("Authorization", "GRAAL-HMAC-SHA256 ").build());
        assertThat(GraalSecurityConfig.signedDeviceRequest(empty).block()).isNull();
    }

    @Test
    @DisplayName("revue point 14 : une signature d'appareil HORS des deux routes (DELETE, liste) n'authentifie rien")
    void signatureOutsideDeviceMatcherIsIgnored() {
        for (MockServerHttpRequest request : new MockServerHttpRequest[]{
                MockServerHttpRequest.delete("/api/v1/devices/device-1").header("Authorization", "GRAAL-HMAC-SHA256 c2ln").build(),
                MockServerHttpRequest.get("/api/v1/devices").header("Authorization", "GRAAL-HMAC-SHA256 c2ln").build(),
                MockServerHttpRequest.get("/api/v1/jobs").header("Authorization", "GRAAL-HMAC-SHA256 c2ln").build()}) {
            assertThat(GraalSecurityConfig.deviceSignature(MockServerWebExchange.from(request)).block())
                    .as(request.getMethod() + " " + request.getURI().getPath()).isNull();
        }
        assertThat(GraalSecurityConfig.deviceSignature(MockServerWebExchange.from(
                MockServerHttpRequest.patch("/api/v1/devices/device-1").header("Authorization", "GRAAL-HMAC-SHA256 c2ln").build())).block())
                .isInstanceOf(SignatureAuthenticationToken.class);
    }

    @Test
    @DisplayName("revue point 8 : la query entre dans le chemin présenté au domaine (qui la refuse)")
    void queryEntersThePath() {
        SignatureAuthenticationToken token = (SignatureAuthenticationToken) GraalSecurityConfig.signedDeviceRequest(MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/devices/device-1?attribute=target").header("Authorization", "GRAAL-HMAC-SHA256 c2ln").build())).block();
        assertThat(token.getPath()).isEqualTo("/api/v1/devices/device-1?attribute=target");
    }
}

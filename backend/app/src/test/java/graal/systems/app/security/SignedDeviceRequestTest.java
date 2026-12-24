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
 * ADR 0027: the token of a request signed by a device carries everything the signature covers
 * (method, path, tenant, date, nonce, body digest), so that the domain checks the
 * WHOLE request and not a constant string.
 */
class SignedDeviceRequestTest {

    @Test
    @DisplayName("the headers of the signed request arrive in the token, and the canonical string carries them")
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
    @DisplayName("a GET without a digest signs that of an empty body; an empty signature makes no token")
    void getWithoutBodyAndEmptySignature() {
        MockServerWebExchange get = MockServerWebExchange.from(MockServerHttpRequest
                .get("/api/v1/devices/device-1").header("Authorization", "GRAAL-HMAC-SHA256 c2ln").build());
        SignatureAuthenticationToken token = (SignatureAuthenticationToken) GraalSecurityConfig.signedDeviceRequest(get).block();
        assertThat(token.getContentSha256()).isEqualTo(SignatureAuthenticationToken.EMPTY_BODY_SHA256)
                .isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
        assertThat(token.isComplete()).as("without date or nonce: legacy shape, refused by the domain").isFalse();

        MockServerWebExchange empty = MockServerWebExchange.from(MockServerHttpRequest
                .get("/api/v1/devices/device-1").header("Authorization", "GRAAL-HMAC-SHA256 ").build());
        assertThat(GraalSecurityConfig.signedDeviceRequest(empty).block()).isNull();
    }

    @Test
    @DisplayName("review point 14: a device signature OUTSIDE the two routes (DELETE, list) authenticates nothing")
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
    @DisplayName("review point 8: the query goes into the path presented to the domain (which refuses it)")
    void queryEntersThePath() {
        SignatureAuthenticationToken token = (SignatureAuthenticationToken) GraalSecurityConfig.signedDeviceRequest(MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/devices/device-1?attribute=target").header("Authorization", "GRAAL-HMAC-SHA256 c2ln").build())).block();
        assertThat(token.getPath()).isEqualTo("/api/v1/devices/device-1?attribute=target");
    }
}

package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.doc.ApiDocConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The interactive documentation of the contract (decision D3 of 2026-10-27, debt 24) in the REAL
 * {@code graal-api}: the page and its files are public, served by graal-api (no external URL in
 * the page), under a policy that forbids any loading outside the origin and that Spring Security
 * does not overwrite; the contract is behind a token (publication closed by default), readable by any
 * signed-in user, even without assignment, and never with the token of another realm.
 */
class ApiDocsContextTest extends FullContextTest {

    static final String DOCS = ApiDocConfiguration.DOCS;

    /** The bundle (1.5 MB) and the contract (≈ 1.3 MB) exceed the 256 KiB that the test client buffers in memory. */
    private org.springframework.test.web.reactive.server.WebTestClient large;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        this.large = this.client.mutate().codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(16 * 1024 * 1024)).build();
    }

    @Test
    @DisplayName("the page is public, without any external URL, under its closed CSP and framable by its own origin only")
    void thePageIsPublicAndSelfContained() {
        EntityExchangeResult<byte[]> page = this.client.get().uri(DOCS).accept(MediaType.TEXT_HTML).exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.TEXT_HTML)
                .expectBody().returnResult();
        HttpHeaders headers = page.getResponseHeaders();
        String csp = headers.getFirst("Content-Security-Policy");
        assertThat(csp).contains("default-src 'none'").contains("script-src 'self';").contains("connect-src 'self';")
                .contains("frame-ancestors 'self'").doesNotContain("unsafe-eval").doesNotContain("http");
        // Spring Security sets DENY by default: the page's value must win, otherwise the console does not embed it.
        assertThat(headers.get("X-Frame-Options")).containsExactly("SAMEORIGIN");
        assertThat(headers.getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
        String html = new String(page.getResponseBody(), StandardCharsets.UTF_8);
        assertThat(html).contains("src=\"docs/assets/swagger-ui-bundle.js\"").contains("src=\"docs/assets/graal-docs.js\"")
                .contains("href=\"docs/assets/swagger-ui.css\"");
        assertThat(html).as("no external resource").doesNotContain("http://").doesNotContain("https://").doesNotContain("//cdn");
    }

    @Test
    @DisplayName("the files of the page are public, as a closed list: neither the distribution index, nor traversal")
    void assetsAreAClosedList() {
        this.client.get().uri(DOCS + "/assets/swagger-ui-bundle.js").exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.parseMediaType("text/javascript"))
                .expectHeader().valueEquals("X-Frame-Options", "SAMEORIGIN");
        this.client.get().uri(DOCS + "/assets/swagger-ui.css").exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.parseMediaType("text/css"));
        String script = this.client.get().uri(DOCS + "/assets/graal-docs.js").exchange()
                .expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody();
        assertThat(script).contains("validatorUrl: null").contains("queryConfigEnabled: false");
        // The distribution's swagger-initializer.js and index.html point to petstore.swagger.io.
        for (String refused : new String[]{"swagger-initializer.js", "index.html", "swagger-ui.js", "oauth2-redirect.html",
                "application.yml"}) {
            this.client.get().uri(DOCS + "/assets/" + refused).exchange().expectStatus().isNotFound();
        }
        // Traversal: refused by the Spring Security firewall (400) or by the closed list (404), never served.
        for (String traversal : new String[]{"..%2F..%2Fapplication.yml", "%2E%2E%2Fapplication.yml"}) {
            this.client.get().uri(DOCS + "/assets/" + traversal).exchange().expectStatus().is4xxClientError();
        }
    }

    @Test
    @DisplayName("gzip and ETag: the 1.5 MB bundle is not sent again at each opening")
    void assetsAreCompressedAndRevalidated() throws Exception {
        // The JDK client, not WebTestClient: Reactor Netty's one asks for gzip and decompresses on its own,
        // removing Content-Encoding — it would never see what the server really sends.
        java.net.http.HttpClient http = java.net.http.HttpClient.newHttpClient();
        java.net.URI bundle = java.net.URI.create("http://localhost:" + this.context.getEnvironment().getProperty("local.server.port")
                + DOCS + "/assets/swagger-ui-bundle.js");
        java.net.http.HttpResponse<byte[]> plain = http.send(java.net.http.HttpRequest.newBuilder(bundle).GET().build(),
                java.net.http.HttpResponse.BodyHandlers.ofByteArray());
        assertThat(plain.statusCode()).isEqualTo(200);
        assertThat(plain.headers().firstValue(HttpHeaders.CONTENT_ENCODING)).isEmpty();
        String etag = plain.headers().firstValue(HttpHeaders.ETAG).orElseThrow();

        java.net.http.HttpResponse<byte[]> gzip = http.send(java.net.http.HttpRequest.newBuilder(bundle)
                .header(HttpHeaders.ACCEPT_ENCODING, "gzip, br").GET().build(), java.net.http.HttpResponse.BodyHandlers.ofByteArray());
        assertThat(gzip.statusCode()).isEqualTo(200);
        assertThat(gzip.headers().firstValue(HttpHeaders.CONTENT_ENCODING)).contains("gzip");
        assertThat(gzip.body()).hasSizeLessThan(plain.body().length / 2);
        try (java.util.zip.GZIPInputStream in = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(gzip.body()))) {
            assertThat(in.readAllBytes()).isEqualTo(plain.body());
        }

        java.net.http.HttpResponse<byte[]> revalidated = http.send(java.net.http.HttpRequest.newBuilder(bundle)
                .header(HttpHeaders.IF_NONE_MATCH, etag).GET().build(), java.net.http.HttpResponse.BodyHandlers.ofByteArray());
        assertThat(revalidated.statusCode()).isEqualTo(304);
        assertThat(revalidated.body()).isEmpty();
    }

    @Test
    @DisplayName("the contract: 401 without a token (publication closed by default), 200 for a member without an assignment")
    void theContractNeedsAToken() {
        this.client.get().uri(DOCS + "/openapi.json").header("X-Tenant", FullContext.TENANT_A).exchange()
                .expectStatus().isUnauthorized();

        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        this.large.get().uri(DOCS + "/openapi.json").header("X-Tenant", FullContext.TENANT_A)
                .header("Authorization", "Bearer " + carole).accept(MediaType.APPLICATION_JSON).exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectHeader().valueEquals("X-Frame-Options", "SAMEORIGIN")
                .expectBody()
                .jsonPath("$.openapi").isEqualTo("3.0.3")
                .jsonPath("$.servers[0].url").isEqualTo("/api/v1")
                .jsonPath("$.components.securitySchemes.bearer.scheme").isEqualTo("bearer")
                .jsonPath("$.components.securitySchemes.tenant.name").isEqualTo("X-Tenant")
                .jsonPath("$.components.schemas.Error").exists()
                .jsonPath("$.paths['/docs/openapi.json'].get.operationId").isEqualTo("getApiDocumentationContract");
    }

    @Test
    @DisplayName("the contract: the token of another realm does not read it")
    void aTokenOfAnotherRealmIsRefused() {
        String bob = FullContext.userToken(FullContext.REALM_B, "sub-b");
        this.client.get().uri(DOCS + "/openapi.json").header("X-Tenant", FullContext.TENANT_A)
                .header("Authorization", "Bearer " + bob).exchange()
                .expectStatus().isUnauthorized();
    }
}

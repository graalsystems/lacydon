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
 * La documentation interactive du contrat (décision D3 du 2026-10-27, dette 24) dans le VRAI
 * {@code graal-api} : la page et ses fichiers sont publics, servis par graal-api (aucune URL externe dans
 * la page), sous une politique qui interdit tout chargement hors de l'origine et que Spring Security
 * n'écrase pas ; le contrat est derrière un jeton (publication fermée par défaut), lisible par tout
 * utilisateur connecté, même sans affectation, et jamais avec le jeton d'un autre realm.
 */
class ApiDocsContextTest extends FullContextTest {

    static final String DOCS = ApiDocConfiguration.DOCS;

    /** Le bundle (1,5 Mo) et le contrat (≈ 1,3 Mo) dépassent les 256 Kio que le client de test met en mémoire. */
    private org.springframework.test.web.reactive.server.WebTestClient large;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        this.large = this.client.mutate().codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(16 * 1024 * 1024)).build();
    }

    @Test
    @DisplayName("la page est publique, sans URL externe, sous sa CSP fermée et cadrable par la seule origine")
    void thePageIsPublicAndSelfContained() {
        EntityExchangeResult<byte[]> page = this.client.get().uri(DOCS).accept(MediaType.TEXT_HTML).exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.TEXT_HTML)
                .expectBody().returnResult();
        HttpHeaders headers = page.getResponseHeaders();
        String csp = headers.getFirst("Content-Security-Policy");
        assertThat(csp).contains("default-src 'none'").contains("script-src 'self';").contains("connect-src 'self';")
                .contains("frame-ancestors 'self'").doesNotContain("unsafe-eval").doesNotContain("http");
        // Spring Security pose DENY par défaut : la valeur de la page doit gagner, sinon la console ne l'embarque pas.
        assertThat(headers.get("X-Frame-Options")).containsExactly("SAMEORIGIN");
        assertThat(headers.getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
        String html = new String(page.getResponseBody(), StandardCharsets.UTF_8);
        assertThat(html).contains("src=\"docs/assets/swagger-ui-bundle.js\"").contains("src=\"docs/assets/graal-docs.js\"")
                .contains("href=\"docs/assets/swagger-ui.css\"");
        assertThat(html).as("aucune ressource externe").doesNotContain("http://").doesNotContain("https://").doesNotContain("//cdn");
    }

    @Test
    @DisplayName("les fichiers de la page sont publics, en liste fermée : ni l'index de la distribution, ni traversée")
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
        // Le swagger-initializer.js et l'index.html de la distribution pointent vers petstore.swagger.io.
        for (String refused : new String[]{"swagger-initializer.js", "index.html", "swagger-ui.js", "oauth2-redirect.html",
                "application.yml"}) {
            this.client.get().uri(DOCS + "/assets/" + refused).exchange().expectStatus().isNotFound();
        }
        // Traversée : refusée par le pare-feu de Spring Security (400) ou par la liste fermée (404), jamais servie.
        for (String traversal : new String[]{"..%2F..%2Fapplication.yml", "%2E%2E%2Fapplication.yml"}) {
            this.client.get().uri(DOCS + "/assets/" + traversal).exchange().expectStatus().is4xxClientError();
        }
    }

    @Test
    @DisplayName("gzip et ETag : le bundle de 1,5 Mo ne repart pas à chaque ouverture")
    void assetsAreCompressedAndRevalidated() throws Exception {
        // Le client JDK, pas WebTestClient : celui de Reactor Netty demande gzip et décompresse de lui-même, en
        // retirant Content-Encoding — il ne verrait jamais ce que le serveur envoie vraiment.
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
    @DisplayName("le contrat : 401 sans jeton (publication fermée par défaut), 200 pour un membre sans affectation")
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
    @DisplayName("le contrat : le jeton d'un autre realm ne le lit pas")
    void aTokenOfAnotherRealmIsRefused() {
        String bob = FullContext.userToken(FullContext.REALM_B, "sub-b");
        this.client.get().uri(DOCS + "/openapi.json").header("X-Tenant", FullContext.TENANT_A)
                .header("Authorization", "Bearer " + bob).exchange()
                .expectStatus().isUnauthorized();
    }
}

package graal.systems.app.style;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import graal.systems.system.adapter.RealmThemeAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * F9.11 (2026-10-10) sur le vrai contexte : la marque blanche d'un locataire ({@code PATCH /style}) —
 * nom, logo https, couleur {@code #RRGGBB}, theme de connexion installe — validee (400
 * {@code STYLE_INVALID} nomme, rien d'ecrit), le theme reporte sur le realm du locataire AVANT
 * l'ecriture, et relue par {@code GET /style}. Le report dans un vrai Keycloak :
 * {@code KeycloakFederationLiveTest#theLoginThemeReachesTheRealm}.
 */
class StyleContextTest extends FullContextTest {

    static final MediaType STYLE = MediaType.parseMediaType("application/vnd.graal.systems.v1.style+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");

    @MockitoBean
    RealmThemeAdapter themes;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql("delete from s_system.style_logo where id in ('" + FullContext.TENANT_A + "', '" + FullContext.TENANT_B + "')");
        FullContext.sql("delete from s_system.style where id in ('" + FullContext.TENANT_A + "', '" + FullContext.TENANT_B + "')");
        when(this.themes.applyLoginTheme(any(), any())).thenReturn(Mono.empty());
        when(this.themes.applyCustomDomain(any(), any(), any())).thenReturn(Mono.empty());
    }

    private EntityExchangeResult<String> patch(String subject, String body) {
        return this.client.patch().uri("/api/v1/style").accept(STYLE).contentType(PATCH)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, subject))
                .header("X-Tenant", FullContext.TENANT_A)
                .bodyValue(body)
                .exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("une marque blanche valide est ecrite, le theme part au realm, GET /style la relit")
    void aValidStyleIsWrittenAndTheThemeApplied() {
        EntityExchangeResult<String> result = patch("sub-a", "[{\"op\":\"add\",\"path\":\"/metadata\",\"value\":{"
                + "\"brand_name\":\"Energie SA\",\"logo_url\":\"https://cdn.energie.example/logo.svg\","
                + "\"primary_color\":\"#0A7A5B\",\"login_theme\":\"keycloak\"}}]");
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(200);
        verify(this.themes).applyLoginTheme(any(), eq("keycloak"));
        String read = this.client.get().uri("/api/v1/style").accept(STYLE)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .header("X-Tenant", FullContext.TENANT_A)
                .exchange().expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();
        assertThat(read).contains("\"brand_name\":\"Energie SA\"").contains("#0A7A5B");
    }

    @Test
    @DisplayName("forme invalide : 400 STYLE_INVALID qui nomme le champ, rien d'ecrit, aucun appel a Keycloak")
    void invalidStylesAreRefused() {
        String[][] cases = {
                {"\"primary_color\":\"rouge\"", "primary_color"},
                {"\"logo_url\":\"http://cdn.example/logo.png\"", "logo_url"},
                {"\"logo_url\":\"javascript:alert(1)\"", "logo_url"},
                {"\"login_theme\":\"theme-absent\"", "login_theme"},
                {"\"custom_domain\":\"https://console.energie.example\"", "custom_domain"},
                {"\"custom_domain\":\"*.energie.example\"", "custom_domain"},
                {"\"custom_domain\":\"console.energie.example:8443\"", "custom_domain"},
                {"\"custom_domain\":\"localhost\"", "custom_domain"},
        };
        for (String[] c : cases) {
            EntityExchangeResult<String> result = patch("sub-a", "[{\"op\":\"add\",\"path\":\"/metadata\",\"value\":{" + c[0] + "}}]");
            assertThat(result.getStatus().value()).as("%s → %s", c[0], result.getResponseBody()).isEqualTo(400);
            assertThat(result.getResponseBody()).contains("STYLE_INVALID").contains(c[1]);
        }
        assertThat(FullContext.queryString("select count(*) from s_system.style where id = '" + FullContext.TENANT_A + "'")).isEqualTo("0");
        verify(this.themes, never()).applyLoginTheme(any(), any());
        verify(this.themes, never()).applyCustomDomain(any(), any(), any());
    }

    @Test
    @DisplayName("F9.11 domaine personnalise : admis par le realm AVANT l'ecriture, puis resolu publiquement vers le locataire et son realm")
    void aCustomDomainIsDeclaredThenResolvedPublicly() {
        EntityExchangeResult<String> result = patch("sub-a",
                "[{\"op\":\"add\",\"path\":\"/metadata\",\"value\":{\"custom_domain\":\"Console.Energie.example\"}}]");
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(200);
        assertThat(result.getResponseBody()).contains("\"custom_domain\":\"console.energie.example\"");
        verify(this.themes).applyCustomDomain(any(), eq(null), eq("console.energie.example"));

        // Public : sans jeton.
        String found = this.client.get().uri("/api/v1/domains/console.energie.example")
                .exchange().expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();
        assertThat(found).contains("\"id\":\"" + FullContext.TENANT_A + "\"").contains("\"realm\":\"" + FullContext.REALM_A + "\"");
        this.client.get().uri("/api/v1/domains/inconnu.example").exchange().expectStatus().isNotFound()
                .expectBody(String.class).value(body -> assertThat(body).contains("DOMAIN_NOT_FOUND"));

        // Changement de domaine : l'ancien sort des redirections, le nouveau y entre.
        assertThat(patch("sub-a", "[{\"op\":\"replace\",\"path\":\"/metadata/custom_domain\",\"value\":\"data.energie.example\"}]")
                .getStatus().value()).isEqualTo(200);
        verify(this.themes).applyCustomDomain(any(), eq("console.energie.example"), eq("data.energie.example"));
        this.client.get().uri("/api/v1/domains/console.energie.example").exchange().expectStatus().isNotFound();
    }

    @Test
    @DisplayName("F9.11 domaine deja pris par un autre locataire : 400 STYLE_INVALID, rien d'ecrit, realm intact")
    void aCustomDomainIsUniqueAcrossTenants() {
        FullContext.sql("insert into s_system.style (id, created, updated, metadata) values ('" + FullContext.TENANT_B
                + "', now(), now(), '{\"custom_domain\":\"console.energie.example\"}')");
        EntityExchangeResult<String> result = patch("sub-a",
                "[{\"op\":\"add\",\"path\":\"/metadata\",\"value\":{\"custom_domain\":\"console.energie.example\"}}]");
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("STYLE_INVALID").contains("custom_domain");
        verify(this.themes, never()).applyCustomDomain(any(), any(), any());
        assertThat(FullContext.queryString("select count(*) from s_system.style where id = '" + FullContext.TENANT_A + "'")).isEqualTo("0");
    }

    @Test
    @DisplayName("F9.11 Keycloak refuse la redirection : l'erreur remonte, le domaine n'est pas ecrit")
    void aRedirectFailureWritesNothing() {
        when(this.themes.applyCustomDomain(any(), any(), any())).thenReturn(Mono.error(
                graal.systems.system.StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException()));
        assertThat(patch("sub-a", "[{\"op\":\"add\",\"path\":\"/metadata\",\"value\":{\"custom_domain\":\"console.energie.example\"}}]")
                .getStatus().value()).isEqualTo(400);
        assertThat(FullContext.queryString("select count(*) from s_system.style where id = '" + FullContext.TENANT_A + "'")).isEqualTo("0");
    }

    @Test
    @DisplayName("un theme que Keycloak refuse : l'erreur remonte, rien n'est ecrit")
    void aThemeFailureWritesNothing() {
        when(this.themes.applyLoginTheme(any(), any())).thenReturn(Mono.error(
                graal.systems.system.StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException()));
        EntityExchangeResult<String> result = patch("sub-a", "[{\"op\":\"add\",\"path\":\"/metadata\",\"value\":{\"login_theme\":\"graal\"}}]");
        assertThat(result.getStatus().value()).isEqualTo(400);
        assertThat(FullContext.queryString("select count(*) from s_system.style where id = '" + FullContext.TENANT_A + "'")).isEqualTo("0");
    }

    @Test
    @DisplayName("sans /tenant/admin : 403")
    void onlyTheTenantAdministrator() {
        assertThat(patch("sub-c", "[{\"op\":\"add\",\"path\":\"/metadata\",\"value\":{\"brand_name\":\"x\"}}]").getStatus().value()).isEqualTo(403);
    }

    // ---- Marque blanche avant connexion (2026-11-17) -------------------------------------------------------

    static final String SVG_OK = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 10 10\"><rect width=\"10\" height=\"10\" fill=\"#0A7A5B\"/></svg>";

    private EntityExchangeResult<String> putLogo(String subject, MediaType type, byte[] body) {
        return this.client.put().uri("/api/v1/style/logo").accept(STYLE).contentType(type)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, subject))
                .header("X-Tenant", FullContext.TENANT_A)
                .bodyValue(body)
                .exchange().expectBody(String.class).returnResult();
    }

    private static final MediaType SVG = MediaType.parseMediaType("image/svg+xml");

    @Test
    @DisplayName("logo televerse : servi SANS jeton par l'origine de l'API, inerte (nosniff, CSP), ETag ; logo_url pointe dessus")
    void anUploadedLogoIsServedPublicly() {
        EntityExchangeResult<String> result = putLogo("sub-a", SVG, SVG_OK.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(result.getStatus().value()).as("reponse : %s", result.getResponseBody()).isEqualTo(200);
        assertThat(result.getResponseBody()).contains("\"logo_url\":\"/api/v1/brand/" + FullContext.TENANT_A + "/logo?v=");

        var served = this.client.get().uri("/api/v1/brand/" + FullContext.TENANT_A + "/logo")
                .exchange().expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(SVG)
                .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
                .expectHeader().value("Content-Security-Policy", csp -> assertThat(csp).contains("default-src 'none'").contains("sandbox"))
                .expectHeader().exists("ETag")
                .expectBody(String.class).returnResult();
        assertThat(served.getResponseBody()).isEqualTo(SVG_OK);
        String etag = served.getResponseHeaders().getETag();
        this.client.get().uri("/api/v1/brand/" + FullContext.TENANT_A + "/logo").header("If-None-Match", etag)
                .exchange().expectStatus().isNotModified();
        this.client.get().uri("/api/v1/brand/" + FullContext.TENANT_B + "/logo").exchange().expectStatus().isNotFound()
                .expectBody(String.class).value(body -> assertThat(body).contains("LOGO_NOT_FOUND"));
    }

    @Test
    @DisplayName("un logo hostile ou trop gros est refuse (400 STYLE_INVALID), rien n'est range ni pointe")
    void aHostileOrOversizedLogoIsRefused() {
        byte[] script = "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] external = "<svg xmlns=\"http://www.w3.org/2000/svg\"><image href=\"https://evil.example/x.png\"/></svg>".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] huge = new byte[300 * 1024];
        java.util.Arrays.fill(huge, (byte) 'a');
        for (byte[] body : new byte[][]{script, external, huge}) {
            EntityExchangeResult<String> result = putLogo("sub-a", SVG, body);
            assertThat(result.getStatus().value()).isEqualTo(400);
            assertThat(result.getResponseBody()).contains("STYLE_INVALID");
        }
        EntityExchangeResult<String> notPng = putLogo("sub-a", MediaType.IMAGE_PNG, SVG_OK.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(notPng.getStatus().value()).isEqualTo(400);
        assertThat(FullContext.queryString("select count(*) from s_system.style_logo where id = '" + FullContext.TENANT_A + "'")).isEqualTo("0");
        assertThat(FullContext.queryString("select count(*) from s_system.style where id = '" + FullContext.TENANT_A + "'")).isEqualTo("0");
        assertThat(this.client.put().uri("/api/v1/style/logo").accept(STYLE).contentType(MediaType.IMAGE_GIF)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .header("X-Tenant", FullContext.TENANT_A).bodyValue(new byte[]{1, 2, 3})
                .exchange().expectBody(String.class).returnResult().getStatus().value()).isEqualTo(415);
    }

    @Test
    @DisplayName("sans /tenant/admin : 403 pour televerser comme pour retirer, aucun logo range")
    void logoWritesNeedTheTenantAdministrator() {
        assertThat(putLogo("sub-c", SVG, SVG_OK.getBytes(java.nio.charset.StandardCharsets.UTF_8)).getStatus().value()).isEqualTo(403);
        assertThat(this.client.delete().uri("/api/v1/style/logo").accept(STYLE)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-c"))
                .header("X-Tenant", FullContext.TENANT_A)
                .exchange().expectBody(String.class).returnResult().getStatus().value()).isEqualTo(403);
        assertThat(FullContext.queryString("select count(*) from s_system.style_logo")).isEqualTo("0");
    }

    @Test
    @DisplayName("le lookup PUBLIC du domaine rend la marque (nom, couleur, logo same-origin) et rien d'autre ; DELETE retire le logo")
    void theDomainLookupCarriesThePublicBrandOnly() {
        assertThat(patch("sub-a", "[{\"op\":\"add\",\"path\":\"/metadata\",\"value\":{\"custom_domain\":\"data.energie.example\","
                + "\"brand_name\":\"Energie SA\",\"primary_color\":\"#0A7A5B\",\"login_theme\":\"keycloak\","
                + "\"internal_note\":\"ne pas publier\"}}]").getStatus().value()).isEqualTo(200);
        assertThat(putLogo("sub-a", SVG, SVG_OK.getBytes(java.nio.charset.StandardCharsets.UTF_8)).getStatus().value()).isEqualTo(200);

        String found = this.client.get().uri("/api/v1/domains/data.energie.example")
                .exchange().expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody();
        assertThat(found).contains("\"brand\":{\"brand_name\":\"Energie SA\",\"primary_color\":\"#0A7A5B\",\"logo_url\":\"/api/v1/brand/"
                + FullContext.TENANT_A + "/logo?v=");
        assertThat(found).doesNotContain("internal_note").doesNotContain("login_theme").doesNotContain("ne pas publier");

        // Un logo_url externe (https) reste accepte a l'ecriture mais n'est JAMAIS expose avant connexion : la CSP le bloque.
        assertThat(patch("sub-a", "[{\"op\":\"replace\",\"path\":\"/metadata/logo_url\",\"value\":\"https://cdn.energie.example/logo.png\"}]")
                .getStatus().value()).isEqualTo(200);
        assertThat(this.client.get().uri("/api/v1/domains/data.energie.example").exchange().expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody()).doesNotContain("logo_url").doesNotContain("cdn.energie.example");
        // Le chemin du logo d'un AUTRE locataire est refuse.
        EntityExchangeResult<String> other = patch("sub-a", "[{\"op\":\"replace\",\"path\":\"/metadata/logo_url\",\"value\":\"/api/v1/brand/"
                + FullContext.TENANT_B + "/logo\"}]");
        assertThat(other.getStatus().value()).isEqualTo(400);

        // Retrait : le logo et le logo_url qui y pointait disparaissent.
        assertThat(putLogo("sub-a", SVG, SVG_OK.getBytes(java.nio.charset.StandardCharsets.UTF_8)).getStatus().value()).isEqualTo(200);
        EntityExchangeResult<String> deleted = this.client.delete().uri("/api/v1/style/logo").accept(STYLE)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .header("X-Tenant", FullContext.TENANT_A)
                .exchange().expectStatus().isOk().expectBody(String.class).returnResult();
        assertThat(deleted.getResponseBody()).doesNotContain("logo_url").contains("Energie SA");
        this.client.get().uri("/api/v1/brand/" + FullContext.TENANT_A + "/logo").exchange().expectStatus().isNotFound();
    }

    @Test
    @DisplayName("un domaine sans marque : le lookup garde sa forme d'avant (id, realm, domain), sans cle brand")
    void aDomainWithoutBrandKeepsItsShape() {
        assertThat(patch("sub-a", "[{\"op\":\"add\",\"path\":\"/metadata\",\"value\":{\"custom_domain\":\"nu.energie.example\"}}]")
                .getStatus().value()).isEqualTo(200);
        assertThat(this.client.get().uri("/api/v1/domains/nu.energie.example").exchange().expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody()).doesNotContain("brand");
    }
}

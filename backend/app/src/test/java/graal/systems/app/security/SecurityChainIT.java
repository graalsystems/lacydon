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
 * Les routes publiques de {@code graal-api} — et seulement elles.
 *
 * <p>Mesure faite en montant la plateforme sur k3d :
 * {@code GET /api/v1/tenants/{id}?attribute=realm} répondait <strong>401</strong>, alors que
 * {@code GraalSecurityConfig.PUBLIC_MATCHER} la déclare publique. C'est la route dont la page de
 * login de la console a besoin <strong>avant</strong> toute authentification : sans elle, personne
 * ne peut se connecter.</p>
 *
 * <p>Ce test interroge le matcher <strong>directement</strong>, sans base ni contexte Spring
 * complet. C'est ce qui permet de trancher aujourd'hui une question que le rapport k3d déclarait
 * « non isolable tant qu'il n'y a pas de table {@code tenant} » : si le matcher dit
 * {@code match}, alors le 401 ne vient pas de la déclaration des routes publiques, et il faut
 * chercher ailleurs (le handler, ou l'absence de schéma).</p>
 */
class SecurityChainIT {

    @Test
    @DisplayName("le lookup public tenant -> realm est bien reconnu comme public")
    void theRealmLookupIsPublic() {
        assertThat(isPublic(HttpMethod.GET, "/api/v1/tenants/graal-admin?attribute=realm")).isTrue();
        assertThat(isPublic(HttpMethod.GET, "/api/v1/tenants/energie-demo?attribute=realm")).isTrue();
        // La casse du paramètre ne doit pas décider de l'accès à la page de login.
        assertThat(isPublic(HttpMethod.GET, "/api/v1/tenants/graal-admin?attribute=REALM")).isTrue();
    }

    @Test
    @DisplayName("sans le paramètre, la même route reste authentifiée — c'est la fiche complète")
    void theFullTenantRecordStaysPrivate() {
        assertThat(isPublic(HttpMethod.GET, "/api/v1/tenants/graal-admin")).isFalse();
        assertThat(isPublic(HttpMethod.GET, "/api/v1/tenants/graal-admin?attribute=metadata")).isFalse();
        assertThat(isPublic(HttpMethod.DELETE, "/api/v1/tenants/graal-admin?attribute=realm")).isFalse();
        assertThat(isPublic(HttpMethod.GET, "/api/v1/tenants?attribute=realm")).isFalse();
    }

    @Test
    @DisplayName("les trois autres exceptions publiques, et rien de plus")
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
    @DisplayName("la signature HMAC n'est acceptée que sur les deux routes d'agent")
    void theHmacSignatureIsNarrow() {
        assertThat(matches(GraalSecurityConfig.DEVICE_MATCHER, HttpMethod.GET, "/api/v1/devices/device-1")).isTrue();
        assertThat(matches(GraalSecurityConfig.DEVICE_MATCHER, HttpMethod.PATCH, "/api/v1/devices/device-1")).isTrue();

        assertThat(matches(GraalSecurityConfig.DEVICE_MATCHER, HttpMethod.DELETE, "/api/v1/devices/device-1")).isFalse();
        assertThat(matches(GraalSecurityConfig.DEVICE_MATCHER, HttpMethod.GET, "/api/v1/jobs")).isFalse();
        assertThat(matches(GraalSecurityConfig.DEVICE_MATCHER, HttpMethod.GET, "/api/v1/secrets/secret-1")).isFalse();
    }

    @Test
    @DisplayName("la classe qui porte la chaîne de sécurité est bien enregistrable comme configuration")
    void theSecurityChainIsActuallyRegistered() {
        // En Spring Security 6, @EnableWebFluxSecurity portait @Configuration en méta-annotation.
        // En 7.1.1 elle ne le porte plus (vérifié au javap). Sans @Configuration explicite, cette
        // classe n'est jamais enregistrée, son bean springSecurityFilterChain n'existe pas, et
        // Spring Boot fournit sa chaîne par défaut — httpBasic, CSRF actif,
        // anyExchange().authenticated(). Mesuré sur l'image, contre une vraie base :
        //   GET /api/v1/tenants/graal-admin?attribute=realm -> 401 WWW-Authenticate: Basic
        //   POST /api/v1/devices                            -> 403 (CSRF)
        // Toute la sécurité multi-realm était du code mort, et rien ne le disait.
        assertThat(org.springframework.core.annotation.AnnotationUtils.findAnnotation(
                GraalSecurityConfig.class, org.springframework.context.annotation.Configuration.class))
                .as("GraalSecurityConfig doit être une @Configuration, sinon la chaîne n'existe pas")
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

package graal.systems.app.security;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.rest.TenantUtils;
import graal.systems.rest.security.TenantBasedReactiveAuthenticationManagerResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;
import org.springframework.security.oauth2.server.resource.web.server.authentication.ServerBearerTokenAuthenticationConverter;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Un jeton de run (ADR 0029) n'est accepté que sous {@code /iceberg/} et le proxy MLflow (ADR 0042) : au convertisseur ET au
 * résolveur. Ailleurs, la requête est anonyme (401), même si le jeton est valide.
 */
class RunTokenChainTest {

    // Factice : seul le préfixe compte ici (la signature est vérifiée par RunTokens, testé à part).
    private static final String RUN_TOKEN = TenantBasedReactiveAuthenticationManagerResolver.RUN_TOKEN_PREFIX + "charge-factice.signature-factice";

    private static MockServerWebExchange exchange(String path) {
        // URI.create : le chemin part TEL QUEL (encodé), comme d'un vrai client ; `get(String)` le
        // ré-encoderait (%2e → %252e).
        return MockServerWebExchange.from(MockServerHttpRequest.method(org.springframework.http.HttpMethod.GET, java.net.URI.create(path))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + RUN_TOKEN)
                .header(TenantUtils.X_TENANT_ID, "energie-demo"));
    }

    @Test
    @DisplayName("le convertisseur ne lit un jeton de run que sous /iceberg/")
    void converter() {
        ServerBearerTokenAuthenticationConverter bearer = new ServerBearerTokenAuthenticationConverter();
        StepVerifier.create(GraalSecurityConfig.runToken(exchange("/iceberg/energie-demo/v1/config"), bearer))
                .assertNext(a -> assertThat(((BearerTokenAuthenticationToken) a).getToken()).isEqualTo(RUN_TOKEN))
                .verifyComplete();
        for (String elsewhere : new String[]{"/api/v1/projects", "/push", "/mlflow/energie-demo/p/run-token",
                "/mlflow/energie-demo/p/version", "/mlflow/energie-demo/p/api/2.0/mlflow/../../../api/v1/projects",
                "/mlflow/energie-demo/p/api/2.0/mlflow/%2e%2e/x", "/mlflow/energie-demo/api/2.0/mlflow/runs/get"}) {
            StepVerifier.create(GraalSecurityConfig.runToken(exchange(elsewhere), bearer)).as(elsewhere).verifyComplete();
        }
        // ADR 0042 §2 : le proxy MLflow du projet accepte le jeton de run — depuis le cluster seulement.
        for (String mlflow : new String[]{"/mlflow/energie-demo/p/api/2.0/mlflow/runs/create",
                "/mlflow/energie-demo/p/api/2.0/mlflow-artifacts/artifacts/1/abc/artifacts/model.pkl"}) {
            StepVerifier.create(GraalSecurityConfig.runToken(exchange(mlflow), bearer)).as(mlflow).expectNextCount(1).verifyComplete();
            MockServerWebExchange viaIngress = MockServerWebExchange.from(MockServerHttpRequest.method(org.springframework.http.HttpMethod.GET, java.net.URI.create(mlflow))
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + RUN_TOKEN).header("X-Real-IP", "203.0.113.7"));
            StepVerifier.create(GraalSecurityConfig.runToken(viaIngress, bearer)).as(mlflow + " par l'ingress").verifyComplete();
        }
    }

    @Test
    @DisplayName("chemins encodés, relatifs ou détournés : le jeton de run n'est jamais lu (revue du 2026-10-02, point 9)")
    void encodedAndRelativePaths() {
        ServerBearerTokenAuthenticationConverter bearer = new ServerBearerTokenAuthenticationConverter();
        for (String path : new String[]{
                "/iceberg/energie-demo/v1/../../api/v1/projects",
                "/iceberg/energie-demo/v1/%2e%2e/%2e%2e/api/v1/projects",
                "/iceberg/energie-demo/v1/..%2f..%2fapi/v1/projects",
                "/iceberg/energie-demo/v1/namespaces%2F..%2F..",
                "/iceberg/../api/v1/projects",
                "/iceberg/energie-demo/../autre/v1/config",
                "/%69ceberg/energie-demo/v1/config",
                "/iceberg/energie%2Ddemo/v1/config",
                "/iceberg/energie-demo/v1//config",
                "/iceberg/energie-demo/v1/config;x=1",
                "/iceberg/energie-demo/v1/config%00",
                "/iceberg/energie-demo/v1/%252e%252e/%252e%252e/api/v1/projects",
                "/iceberg/energie-demo/run-token",
                "/iceberg/energie-demo/v2/config",
                "/iceberg//v1/config"}) {
            MockServerWebExchange ex = exchange(path);
            assertThat(TenantBasedReactiveAuthenticationManagerResolver.isRunTokenPath(ex))
                    .as(path + " (brut : " + ex.getRequest().getURI().getRawPath() + ")").isFalse();
            StepVerifier.create(GraalSecurityConfig.runToken(ex, bearer)).as(path).verifyComplete();
        }
        for (String path : new String[]{"/iceberg/energie-demo/v1/config", "/iceberg/energie-demo/v1/namespaces/t_energie_demo/tables/preuve_facade",
                "/iceberg/energie-demo/v1/namespaces/t_energie_demo/tables/t%24snapshots", "/iceberg/energie-demo/v1/aws/s3/sign"}) {
            StepVerifier.create(GraalSecurityConfig.runToken(exchange(path), bearer)).as(path).expectNextCount(1).verifyComplete();
        }
    }

    @Test
    @DisplayName("/iceberg/** arrivé par un ingress (X-Real-IP, X-Forwarded-For) : 404, avant toute authentification (point 10)")
    void icebergIsNotServedThroughAnIngress() {
        graal.systems.system.iceberg.IcebergRestConfig config = new graal.systems.system.iceberg.IcebergRestConfig();
        org.springframework.web.server.WebFilter filter = config.icebergTenantHeaderFilter();
        for (String header : new String[]{"X-Real-IP", "X-Forwarded-For", "Forwarded"}) {
            MockServerWebExchange ex = MockServerWebExchange.from(MockServerHttpRequest.get("/iceberg/energie-demo/v1/config")
                    .header(header, "203.0.113.7"));
            AtomicReference<Boolean> passed = new AtomicReference<>(false);
            filter.filter(ex, e -> { passed.set(true); return Mono.empty(); }).block();
            assertThat(passed.get()).as(header).isFalse();
            assertThat(ex.getResponse().getStatusCode()).as(header).isEqualTo(org.springframework.http.HttpStatus.NOT_FOUND);
        }
        MockServerWebExchange internal = MockServerWebExchange.from(MockServerHttpRequest.get("/iceberg/energie-demo/v1/config"));
        AtomicReference<String> tenant = new AtomicReference<>();
        filter.filter(internal, e -> { tenant.set(e.getRequest().getHeaders().getFirst(TenantUtils.X_TENANT_ID)); return Mono.empty(); }).block();
        assertThat(tenant.get()).isEqualTo("energie-demo");
        // Chemin ENCODÉ (`/%69ceberg` = `/iceberg` pour le routeur) : refusé de la même façon.
        for (String encoded : new String[]{"/%69ceberg/energie-demo/v1/config", "/%49CEBERG/energie-demo/v1/config", "/iceberg%2Fenergie-demo/v1/config"}) {
            MockServerWebExchange ex = MockServerWebExchange.from(MockServerHttpRequest.method(org.springframework.http.HttpMethod.GET,
                    java.net.URI.create(encoded)).header("X-Real-IP", "203.0.113.7"));
            AtomicReference<Boolean> p = new AtomicReference<>(false);
            filter.filter(ex, e -> { p.set(true); return Mono.empty(); }).block();
            assertThat(p.get()).as(encoded).isFalse();
            assertThat(ex.getResponse().getStatusCode()).as(encoded).isEqualTo(org.springframework.http.HttpStatus.NOT_FOUND);
        }
        // Le reste de l'API, lui, passe par l'ingress comme avant.
        MockServerWebExchange api = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/projects").header("X-Real-IP", "203.0.113.7"));
        AtomicReference<Boolean> apiPassed = new AtomicReference<>(false);
        filter.filter(api, e -> { apiPassed.set(true); return Mono.empty(); }).block();
        assertThat(apiPassed.get()).isTrue();
    }

    @Test
    @DisplayName("le résolveur confie le jeton de run à la façade, avec le locataire du chemin ; ailleurs, refus")
    void resolver() {
        AtomicReference<String> seen = new AtomicReference<>();
        TenantBasedReactiveAuthenticationManagerResolver resolver = new TenantBasedReactiveAuthenticationManagerResolver(
                id -> Mono.empty(), null, null, null, Mono::just);
        resolver.setRunTokenAuthentication((tenant, token) -> {
            seen.set(tenant + "|" + token);
            return Mono.just(new TestingAuthenticationToken("identite-1", null));
        });

        StepVerifier.create(resolver.resolve(exchange("/iceberg/energie-demo/v1/namespaces"))
                        .flatMap(m -> m.authenticate(new BearerTokenAuthenticationToken(RUN_TOKEN))))
                .assertNext(a -> assertThat(a.getName()).isEqualTo("identite-1"))
                .verifyComplete();
        assertThat(seen.get()).isEqualTo("energie-demo|" + RUN_TOKEN);

        StepVerifier.create(resolver.resolve(exchange("/api/v1/projects"))
                        .flatMap(m -> m.authenticate(new BearerTokenAuthenticationToken(RUN_TOKEN))))
                .expectError(BadCredentialsException.class).verify();

        TenantBasedReactiveAuthenticationManagerResolver without = new TenantBasedReactiveAuthenticationManagerResolver(
                id -> Mono.empty(), null, null, null, Mono::just);
        StepVerifier.create(without.resolve(exchange("/iceberg/energie-demo/v1/namespaces"))
                        .flatMap(m -> m.authenticate(new BearerTokenAuthenticationToken(RUN_TOKEN))))
                .expectError(BadCredentialsException.class).verify();
    }
}

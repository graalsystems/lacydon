package graal.systems.app.telemetry;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.User;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Hooks;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le MDC de la requête suit ses sauts de fil : {@code spring.reactor.context-propagation: auto}, que
 * l'application pose, est rejoué ici par {@link Hooks#enableAutomaticContextPropagation()}.
 */
class RequestContextWebFilterTest {

    private static boolean wasEnabled;

    @BeforeAll
    static void automaticPropagation() {
        wasEnabled = Hooks.isAutomaticContextPropagationEnabled();
        Hooks.enableAutomaticContextPropagation();
    }

    @AfterAll
    static void restore() {
        // Jamais couper ce que le contexte Spring partagé de la JVM de test a armé.
        if (!wasEnabled) {
            Hooks.disableAutomaticContextPropagation();
        }
    }

    private static InternalAuthentication user() {
        Jwt jwt = Jwt.withTokenValue("jeton").header("alg", "RS256").subject("sub-a").claim("azp", "graal-ui").build();
        User user = User.builder().id("u-1234").username("alice").email("alice@graal.test").build();
        return new InternalAuthentication("locataire-a", AuthenticationType.USER, user, jwt, List.of(), false, null);
    }

    /** Une chaîne qui saute sur un autre fil, puis relève le MDC de ce fil. */
    private static WebFilterChain hop(Map<String, String> seen, AtomicReference<String> thread) {
        return exchange -> Mono.just(1)
                .publishOn(Schedulers.parallel())
                .doOnNext(ignored -> {
                    thread.set(Thread.currentThread().getName());
                    Map<String, String> mdc = MDC.getCopyOfContextMap();
                    if (mdc != null) {
                        seen.putAll(mdc);
                    }
                })
                .then();
    }

    @Test
    @DisplayName("après publishOn(parallel) : locataire, type et id de l'appelant, route du contrat, projet — jamais le nom ni le courriel")
    void theMdcFollowsTheRequestAcrossThreads() {
        Map<String, String> seen = new ConcurrentHashMap<>();
        AtomicReference<String> thread = new AtomicReference<>();
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/projects/p-1/jobs?secret=x"));

        new RequestContextWebFilter().filter(exchange, hop(seen, thread))
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(user()))
                .block();

        assertThat(thread.get()).startsWith("parallel-");
        assertThat(seen).containsEntry(RequestContextWebFilter.TENANT_ID, "locataire-a")
                .containsEntry(RequestContextWebFilter.PRINCIPAL_TYPE, "USER")
                .containsEntry(RequestContextWebFilter.PRINCIPAL_ID, "u-1234")
                .containsEntry(RequestContextWebFilter.ROUTE, "/api/v1/projects/{projectId}/jobs")
                .containsEntry(RequestContextWebFilter.PROJECT_ID, "p-1");
        // RGPD : ni nom d'utilisateur, ni courriel, ni query, ni jeton.
        assertThat(seen.values()).noneMatch(v -> v.contains("alice") || v.contains("secret") || v.contains("jeton"));
        // Le contexte de la requête ne fuit pas sur le fil qui l'a lancée.
        assertThat(MDC.get(RequestContextWebFilter.TENANT_ID)).isNull();
        // Relu par le gestionnaire d'erreurs, hors de la chaîne.
        assertThat((Map<String, String>) exchange.getAttribute(RequestContextWebFilter.ATTRIBUTE))
                .containsEntry(RequestContextWebFilter.TENANT_ID, "locataire-a");
    }

    @Test
    @DisplayName("un agent : son azp ; hors /api/v1 : pas de route ; anonyme : rien")
    void agentsOutsideTheContractAndAnonymous() {
        Jwt jwt = Jwt.withTokenValue("jeton").header("alg", "RS256").subject("service-account-agent-mcp").claim("azp", "agent-mcp").build();
        InternalAuthentication agent = new InternalAuthentication("locataire-a", AuthenticationType.CLIENT, null, jwt, List.of(), false, null);
        RequestContextWebFilter filter = new RequestContextWebFilter();

        Map<String, String> described = filter.describe(MockServerHttpRequest.get("/api/v1/jobs/j-1").build(), agent);
        assertThat(described).containsEntry(RequestContextWebFilter.PRINCIPAL_TYPE, "CLIENT")
                .containsEntry(RequestContextWebFilter.PRINCIPAL_ID, "agent-mcp")
                .containsEntry(RequestContextWebFilter.ROUTE, "/api/v1/jobs/{jobId}")
                .doesNotContainKey(RequestContextWebFilter.PROJECT_ID);

        assertThat(filter.describe(MockServerHttpRequest.get("/mlflow/a/b/api/2.0/x").build(), agent))
                .doesNotContainKey(RequestContextWebFilter.ROUTE);

        Map<String, String> seen = new ConcurrentHashMap<>();
        new RequestContextWebFilter().filter(MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/nulle-part")),
                hop(seen, new AtomicReference<>())).block();
        assertThat(seen).doesNotContainKeys(RequestContextWebFilter.TENANT_ID, RequestContextWebFilter.PRINCIPAL_ID);
    }

    @Test
    @DisplayName("withMdc pose le contexte de la requête le temps de l'action, puis rend le MDC d'avant")
    void withMdcRestoresThePreviousMdc() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/projects"));
        exchange.getAttributes().put(RequestContextWebFilter.ATTRIBUTE, Map.of(RequestContextWebFilter.TENANT_ID, "locataire-a"));
        AtomicReference<String> during = new AtomicReference<>();
        MDC.put(RequestContextWebFilter.TENANT_ID, "avant");
        try {
            RequestContextWebFilter.withMdc(exchange, () -> during.set(MDC.get(RequestContextWebFilter.TENANT_ID)));
            assertThat(during.get()).isEqualTo("locataire-a");
            assertThat(MDC.get(RequestContextWebFilter.TENANT_ID)).isEqualTo("avant");
        } finally {
            MDC.remove(RequestContextWebFilter.TENANT_ID);
        }
    }
}

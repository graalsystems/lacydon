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
 * The request's MDC follows its thread hops: {@code spring.reactor.context-propagation: auto}, which
 * the application sets, is replayed here by {@link Hooks#enableAutomaticContextPropagation()}.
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
        // Never turn off what the test JVM's shared Spring context has armed.
        if (!wasEnabled) {
            Hooks.disableAutomaticContextPropagation();
        }
    }

    private static InternalAuthentication user() {
        Jwt jwt = Jwt.withTokenValue("token").header("alg", "RS256").subject("sub-a").claim("azp", "graal-ui").build();
        User user = User.builder().id("u-1234").username("alice").email("alice@graal.test").build();
        return new InternalAuthentication("tenant-a", AuthenticationType.USER, user, jwt, List.of(), false, null);
    }

    /** A chain that hops to another thread, then captures that thread's MDC. */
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
    @DisplayName("after publishOn(parallel): tenant, caller type and id, contract route, project — never the name or the email address")
    void theMdcFollowsTheRequestAcrossThreads() {
        Map<String, String> seen = new ConcurrentHashMap<>();
        AtomicReference<String> thread = new AtomicReference<>();
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/projects/p-1/jobs?secret=x"));

        new RequestContextWebFilter().filter(exchange, hop(seen, thread))
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(user()))
                .block();

        assertThat(thread.get()).startsWith("parallel-");
        assertThat(seen).containsEntry(RequestContextWebFilter.TENANT_ID, "tenant-a")
                .containsEntry(RequestContextWebFilter.PRINCIPAL_TYPE, "USER")
                .containsEntry(RequestContextWebFilter.PRINCIPAL_ID, "u-1234")
                .containsEntry(RequestContextWebFilter.ROUTE, "/api/v1/projects/{projectId}/jobs")
                .containsEntry(RequestContextWebFilter.PROJECT_ID, "p-1");
        // GDPR: no user name, no email, no query, no token.
        assertThat(seen.values()).noneMatch(v -> v.contains("alice") || v.contains("secret") || v.contains("token"));
        // The request context does not leak onto the thread that launched it.
        assertThat(MDC.get(RequestContextWebFilter.TENANT_ID)).isNull();
        // Read back by the error handler, outside the chain.
        assertThat((Map<String, String>) exchange.getAttribute(RequestContextWebFilter.ATTRIBUTE))
                .containsEntry(RequestContextWebFilter.TENANT_ID, "tenant-a");
    }

    @Test
    @DisplayName("an agent: its azp; outside /api/v1: no route; anonymous: nothing")
    void agentsOutsideTheContractAndAnonymous() {
        Jwt jwt = Jwt.withTokenValue("token").header("alg", "RS256").subject("service-account-agent-mcp").claim("azp", "agent-mcp").build();
        InternalAuthentication agent = new InternalAuthentication("tenant-a", AuthenticationType.CLIENT, null, jwt, List.of(), false, null);
        RequestContextWebFilter filter = new RequestContextWebFilter();

        Map<String, String> described = filter.describe(MockServerHttpRequest.get("/api/v1/jobs/j-1").build(), agent);
        assertThat(described).containsEntry(RequestContextWebFilter.PRINCIPAL_TYPE, "CLIENT")
                .containsEntry(RequestContextWebFilter.PRINCIPAL_ID, "agent-mcp")
                .containsEntry(RequestContextWebFilter.ROUTE, "/api/v1/jobs/{jobId}")
                .doesNotContainKey(RequestContextWebFilter.PROJECT_ID);

        assertThat(filter.describe(MockServerHttpRequest.get("/mlflow/a/b/api/2.0/x").build(), agent))
                .doesNotContainKey(RequestContextWebFilter.ROUTE);

        Map<String, String> seen = new ConcurrentHashMap<>();
        new RequestContextWebFilter().filter(MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/null-part")),
                hop(seen, new AtomicReference<>())).block();
        assertThat(seen).doesNotContainKeys(RequestContextWebFilter.TENANT_ID, RequestContextWebFilter.PRINCIPAL_ID);
    }

    @Test
    @DisplayName("withMdc sets the request context for the duration of the action, then restores the previous MDC")
    void withMdcRestoresThePreviousMdc() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/projects"));
        exchange.getAttributes().put(RequestContextWebFilter.ATTRIBUTE, Map.of(RequestContextWebFilter.TENANT_ID, "tenant-a"));
        AtomicReference<String> during = new AtomicReference<>();
        MDC.put(RequestContextWebFilter.TENANT_ID, "before");
        try {
            RequestContextWebFilter.withMdc(exchange, () -> during.set(MDC.get(RequestContextWebFilter.TENANT_ID)));
            assertThat(during.get()).isEqualTo("tenant-a");
            assertThat(MDC.get(RequestContextWebFilter.TENANT_ID)).isEqualTo("before");
        } finally {
            MDC.remove(RequestContextWebFilter.TENANT_ID);
        }
    }
}

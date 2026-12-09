package graal.systems.support.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.disabled.FeatureDisabledWebExceptionHandler;
import graal.systems.app.errors.InternalErrorWebExceptionHandler;
import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.User;
import graal.systems.support.domain.ClientErrorManager;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.autoconfigure.web.WebProperties;
import org.springframework.boot.webflux.error.DefaultErrorAttributes;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.HandlerStrategies;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.server.WebFilter;
import reactor.core.publisher.Flux;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code POST /api/v1/client-errors} sur la VRAIE route ({@code RestApiConfig#supportApiRouterFunction}), le
 * vrai handler et le vrai {@link ClientErrorManager}, avec les gestionnaires d'erreur de l'application
 * (501 {@code feature_disabled}, 400) : 202, 400, 413, 429, 501. L'authentification (401 sans jeton) est
 * prouvée dans le vrai contexte par {@code ClientErrorsContextTest}.
 */
class ClientErrorHandlerTest {

    static final MediaType CLIENT_ERROR = MediaType.parseMediaType("application/vnd.graal.systems.v1.clienterror+json");
    static final String VALID = """
            {"kind":"query","message":"HTTP 500","stack":"Error: boom\\n    at f (https://c/a.js:1:2)",
             "route":"/energie-demo/jobs","userAgent":"Mozilla/5.0","traceId":"4bf92f3577b34da6","release":"0.1.0"}""";

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private WebTestClient client(boolean enabled, int maxPerMinute) throws Exception {
        ClientErrorManager manager = new ClientErrorManager(enabled, maxPerMinute,
                new StaticListableBeanFactory(Map.of("registry", this.registry)).getBeanProvider(MeterRegistry.class));
        JsonMapper json = JsonMapper.builder().build();
        RouterFunction<?> routes = new RestApiConfig(json)
                .supportApiRouterFunction(Mockito.mock(TicketHandler.class), new ClientErrorHandler(manager, json));

        StaticApplicationContext context = new StaticApplicationContext();
        context.refresh();
        FeatureDisabledWebExceptionHandler disabled = new FeatureDisabledWebExceptionHandler(
                new DefaultErrorAttributes(), new WebProperties(), context, ServerCodecConfigurer.create());
        disabled.afterPropertiesSet();
        InternalErrorWebExceptionHandler internal = new InternalErrorWebExceptionHandler(
                new DefaultErrorAttributes(), new WebProperties(), context, ServerCodecConfigurer.create());
        internal.afterPropertiesSet();

        User user = new User();
        user.setId("usr-alice");
        InternalAuthentication alice = new InternalAuthentication("energie-demo", AuthenticationType.USER, user, null, List.of(), false, null);
        WebFilter authentication = (exchange, chain) -> chain.filter(exchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(alice));
        return WebTestClient.bindToRouterFunction(routes)
                .webFilter(authentication)
                .handlerStrategies(HandlerStrategies.builder().exceptionHandler(disabled).exceptionHandler(internal).build())
                .build();
    }

    private static WebTestClient.ResponseSpec post(WebTestClient client, String body) {
        return client.post().uri("/api/v1/client-errors").header("X-Tenant", "energie-demo")
                .contentType(CLIENT_ERROR).bodyValue(body).exchange();
    }

    @Test
    @DisplayName("un rapport valide : 202 sans corps, compté sous son kind")
    void aValidReportIsAccepted() throws Exception {
        post(client(true, 30), VALID).expectStatus().isAccepted().expectBody().isEmpty();
        assertThat(this.registry.get(ClientErrorManager.METRIC).tag("kind", "query").counter().count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("corps invalide : pas du JSON, pas un objet, champ inconnu, valeur non chaîne, message absent, kind hors liste → 400")
    void invalidBodiesAre400() throws Exception {
        WebTestClient client = client(true, 100);
        for (String body : List.of("pas du json", "[]", "\"x\"", "",
                "{\"kind\":\"query\",\"message\":\"x\",\"password\":\"secret\"}",
                "{\"kind\":\"query\",\"message\":{\"nested\":1}}",
                "{\"kind\":\"query\",\"message\":42}",
                "{\"kind\":\"query\"}",
                "{\"kind\":\"crash\",\"message\":\"x\"}")) {
            String reply = post(client, body).expectStatus().isBadRequest().expectBody(String.class).returnResult().getResponseBody();
            assertThat(reply).as(body).contains("CLIENT_ERROR_INVALID");
        }
        assertThat(this.registry.get(ClientErrorManager.REJECTED_METRIC).tag("reason", "invalid").counter().count()).isEqualTo(9.0);
        assertThat(this.registry.find(ClientErrorManager.METRIC).counter()).isNull();
    }

    @Test
    @DisplayName("corps au-delà de 16 Kio : 413, qu'il annonce sa taille ou arrive par morceaux")
    void oversizedBodiesAre413() throws Exception {
        WebTestClient client = client(true, 100);
        String big = "{\"kind\":\"render\",\"message\":\"" + "x".repeat(ClientErrorHandler.MAX_BODY_BYTES) + "\"}";
        post(client, big).expectStatus().isEqualTo(413).expectBody(String.class)
                .value(reply -> assertThat(reply).contains("CLIENT_ERROR_TOO_LARGE"));

        byte[] bytes = big.getBytes(StandardCharsets.UTF_8);
        Flux<DataBuffer> chunked = Flux.range(0, 4).map(i -> DefaultDataBufferFactory.sharedInstance.wrap(
                java.util.Arrays.copyOfRange(bytes, i * bytes.length / 4, (i + 1) * bytes.length / 4)));
        client.post().uri("/api/v1/client-errors").header("X-Tenant", "energie-demo").contentType(CLIENT_ERROR)
                .body(chunked, DataBuffer.class).exchange()
                .expectStatus().isEqualTo(413);
        assertThat(this.registry.get(ClientErrorManager.REJECTED_METRIC).tag("reason", "too_large").counter().count()).isEqualTo(2.0);
    }

    @Test
    @DisplayName("au-delà du plafond par minute : 429 avec Retry-After, compté avant de lire le corps")
    void theRateLimitAnswers429() throws Exception {
        WebTestClient client = client(true, 2);
        post(client, VALID).expectStatus().isAccepted();
        post(client, "pas du json").expectStatus().isBadRequest();
        post(client, VALID).expectStatus().isEqualTo(429)
                .expectHeader().valueEquals("Retry-After", "60")
                .expectBody(String.class).value(reply -> assertThat(reply).contains("CLIENT_ERROR_RATE_LIMITED"));
        assertThat(this.registry.get(ClientErrorManager.METRIC).tag("kind", "query").counter().count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("graal.client-errors.enabled=false : 501 feature_disabled, jamais 404")
    void theSwitchAnswers501() throws Exception {
        post(client(false, 30), VALID).expectStatus().isEqualTo(501)
                .expectBody(String.class).value(reply -> assertThat(reply).contains("feature_disabled").contains("client-errors"));
    }
}

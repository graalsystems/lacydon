package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Security review (2026-10-19, item 6): the broker hook on a DEDICATED port
 * ({@code graal.edge.broker-hook.port}), which the infra's NetworkPolicy can reserve to the broker. 0: as
 * before, on the API's port.
 */
class EdgeBrokerHookServerTest {

    private static EdgeHandler handler() {
        EdgeBrokerAuth auth = Mockito.mock(EdgeBrokerAuth.class);
        Mockito.when(auth.decide(ArgumentMatchers.anyString(), ArgumentMatchers.anyMap())).thenReturn(Mono.just(true));
        return new EdgeHandler(null, EdgeKeys.of(EdgeTestKeys.p256().getPrivate()), EdgeSettings.defaults(), auth, null, java.time.Instant::now);
    }

    private static WebTestClient api(EdgeHandler handler, EdgeBrokerHookServer hook) {
        return WebTestClient.bindToRouterFunction(new EdgeConfig().edgeRouterFunction(handler, hook)
                        .and(org.springframework.web.reactive.function.server.RouterFunctions.route()
                                .GET("/internal/other", r -> org.springframework.web.reactive.function.server.ServerResponse.ok().bodyValue("served"))
                                .build()))
                .webFilter(new EdgeConfig().edgeInternalPathsOnApiPort(hook))
                .build();
    }

    @Test
    @DisplayName("port 0 (default): nothing listens separately, the API port serves the hook as before")
    void disabledByDefault() {
        EdgeHandler handler = handler();
        EdgeBrokerHookServer hook = new EdgeBrokerHookServer(0, handler);
        hook.start();
        assertThat(hook.isRunning()).isFalse();
        WebTestClient main = api(handler, hook);
        main.post().uri("/internal/edge/broker/user").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .bodyValue("username=d&password=p").exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("allow");
        main.get().uri("/internal/other").exchange().expectStatus().isOk();
    }

    @Test
    @DisplayName("dedicated port: the hook answers there (X-Real-IP guard included), the API port returns 404, and nothing else is served there")
    void dedicatedPort() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        EdgeHandler handler = handler();
        EdgeBrokerHookServer hook = new EdgeBrokerHookServer(port, handler);
        hook.start();
        try {
            assertThat(hook.boundPort()).isEqualTo(port);
            HttpClient http = HttpClient.newHttpClient();
            HttpResponse<String> allowed = http.send(form(port, "/internal/edge/broker/user", null), HttpResponse.BodyHandlers.ofString());
            assertThat(allowed.statusCode()).isEqualTo(200);
            assertThat(allowed.body()).isEqualTo("allow");
            assertThat(http.send(form(port, "/internal/edge/broker/user", "203.0.113.7"), HttpResponse.BodyHandlers.ofString()).statusCode())
                    .as("through a relay").isEqualTo(404);
            assertThat(http.send(form(port, "/api/v1/edge/keys", null), HttpResponse.BodyHandlers.ofString()).statusCode())
                    .as("nothing else on this port").isEqualTo(404);

            WebTestClient main = api(handler, hook);
            main.post().uri("/internal/edge/broker/user").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .bodyValue("username=d&password=p").exchange().expectStatus().isNotFound();
            main.get().uri("/internal/other").exchange().expectStatus().isNotFound();
            main.post().uri(URI.create("/%69nternal/edge/broker/user")).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .bodyValue("username=d&password=p").exchange().expectStatus().isNotFound();
            assertThat(EdgeConfig.InternalPathsFilter.internal("//INTERNAL/edge")).isTrue();
            assertThat(EdgeConfig.InternalPathsFilter.internal("/internals")).isFalse();
            assertThat(EdgeConfig.InternalPathsFilter.internal("/api/v1/edge/keys")).isFalse();
        } finally {
            hook.stop();
        }
        assertThat(hook.isRunning()).isFalse();
    }

    private static HttpRequest form(int port, String path, String realIp) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("username=d&password=p"));
        if (realIp != null) {
            request.header("X-Real-IP", realIp);
        }
        return request.build();
    }
}

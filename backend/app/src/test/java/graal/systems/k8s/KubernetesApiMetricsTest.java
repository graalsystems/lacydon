package graal.systems.k8s;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.sun.net.httpserver.HttpServer;
import graal.systems.core.KubernetesTarget;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.http.HttpRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code graal.k8s.api.requests{verb, code_class}} : l'intercepteur posé par
 * {@link DefaultKubernetesClientFactory} sur chaque client compte les réponses de l'apiserver, sans
 * hôte, chemin ni ressource.
 */
class KubernetesApiMetricsTest {

    private HttpServer server;

    @BeforeEach
    void start() throws IOException {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.createContext("/api/v1/namespaces/graal-run/pods/present", exchange -> {
            byte[] body = """
                    {"apiVersion":"v1","kind":"Pod","metadata":{"name":"present","namespace":"graal-run"}}"""
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        this.server.createContext("/api/v1/namespaces/graal-run/pods/absent", exchange -> {
            byte[] body = """
                    {"apiVersion":"v1","kind":"Status","status":"Failure","reason":"NotFound","code":404}"""
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(404, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        this.server.start();
    }

    @AfterEach
    void stop() {
        this.server.stop(0);
    }

    @Test
    @DisplayName("un client de la fabrique compte ses réponses : GET 2xx, GET 4xx")
    void theFactoryClientCountsResponses() {
        String yaml = """
                apiVersion: v1
                kind: Config
                clusters: [{name: faux, cluster: {server: "http://127.0.0.1:%d"}}]
                users: [{name: graal, user: {token: jeton-de-test}}]
                contexts: [{name: faux, context: {cluster: faux, user: graal, namespace: graal-run}}]
                current-context: faux
                """.formatted(this.server.getAddress().getPort());
        KubernetesTarget target = new KubernetesTarget();
        target.setKubeconfig("base64:" + Base64.getEncoder().encodeToString(yaml.getBytes(StandardCharsets.UTF_8)));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        DefaultKubernetesClientFactory factory = new DefaultKubernetesClientFactory();
        factory.setMeterRegistry(registry);

        KubernetesClient client = factory.getKubernetesClientFromCache(target).block();
        try {
            assertThat(client.pods().inNamespace("graal-run").withName("present").get()).isNotNull();
            assertThat(client.pods().inNamespace("graal-run").withName("absent").get()).isNull();
        } finally {
            client.close();
        }

        assertThat(registry.get("graal.k8s.api.requests").tag("verb", "GET").tag("code_class", "2xx").counter().count()).isEqualTo(1);
        assertThat(registry.get("graal.k8s.api.requests").tag("verb", "GET").tag("code_class", "4xx").counter().count()).isEqualTo(1);
        assertThat(registry.get("graal.k8s.api.requests").counters()).allSatisfy(c ->
                assertThat(c.getId().getTags()).extracting(t -> t.getKey()).containsExactlyInAnyOrder("verb", "code_class"));
    }

    @Test
    @DisplayName("un échec de connexion est compté en « error » ; un verbe inconnu devient OTHER")
    void connectionFailuresAndOddVerbs() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        KubernetesApiMetrics metrics = new KubernetesApiMetrics(registry);
        HttpRequest post = Mockito.mock(HttpRequest.class);
        Mockito.when(post.method()).thenReturn("post");
        HttpRequest odd = Mockito.mock(HttpRequest.class);
        Mockito.when(odd.method()).thenReturn("PROPFIND");

        metrics.afterConnectionFailure(post, new IOException("refusé"));
        metrics.afterConnectionFailure(odd, new IOException("refusé"));

        assertThat(registry.get("graal.k8s.api.requests").tag("verb", "POST").tag("code_class", "error").counter().count()).isEqualTo(1);
        assertThat(registry.get("graal.k8s.api.requests").tag("verb", "OTHER").counter().count()).isEqualTo(1);
        assertThat(KubernetesApiMetrics.codeClass(101)).isEqualTo("1xx");
        assertThat(KubernetesApiMetrics.codeClass(503)).isEqualTo("5xx");
        assertThat(KubernetesApiMetrics.codeClass(0)).isEqualTo("error");
    }
}

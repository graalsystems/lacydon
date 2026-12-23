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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Security review of 2026-10-01, N1: SSRF by redirect. An "apiserver" that answers 302 to
 * an internal address (low-code service, Keycloak, 169.254.169.254) must not be followed —
 * otherwise {@code getLog} returned the body of the target to the user.
 */
class NoRedirectTest {

    private HttpServer server;
    private final AtomicInteger internalHits = new AtomicInteger();

    @BeforeEach
    void start() throws Exception {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // The fake apiserver: every request is redirected to the "internal target".
        this.server.createContext("/api", exchange -> {
            exchange.getResponseHeaders().add("Location", "/internal/secret");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        this.server.createContext("/internal", exchange -> {
            this.internalHits.incrementAndGet();
            byte[] body = "INTERNAL-DATA".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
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
    @DisplayName("an apiserver that answers 302 to an internal address: the redirect is NOT followed")
    void redirectIsNotFollowed() {
        String yaml = """
                apiVersion: v1
                kind: Config
                clusters: [{name: faux, cluster: {server: "http://127.0.0.1:%d"}}]
                users: [{name: graal, user: {token: test-token}}]
                contexts: [{name: faux, context: {cluster: faux, user: graal, namespace: graal-run}}]
                current-context: faux
                """.formatted(this.server.getAddress().getPort());
        KubernetesTarget target = new KubernetesTarget();
        target.setKubeconfig("base64:" + Base64.getEncoder().encodeToString(yaml.getBytes(StandardCharsets.UTF_8)));

        DefaultKubernetesClientFactory factory = new DefaultKubernetesClientFactory();
        KubernetesClient client = factory.getKubernetesClientFromCache(target).block();
        String log;
        try {
            log = client.pods().inNamespace("graal-run").withName("run-pod").getLog();
        } catch (RuntimeException e) {
            log = null;
        } finally {
            client.close();
        }
        assertThat(this.internalHits).as("the redirect target is never called").hasValue(0);
        assertThat(log).as("the target's body does not come back to the user").isNotEqualTo("INTERNAL-DATA");
    }
}

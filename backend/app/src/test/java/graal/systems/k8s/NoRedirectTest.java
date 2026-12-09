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
 * Revue sécurité du 2026-10-01, N1 : SSRF par redirection. Un « apiserver » qui répond 302 vers
 * une adresse interne (service low-code, Keycloak, 169.254.169.254) ne doit pas être suivi —
 * {@code getLog} rendait sinon le corps de la cible à l'utilisateur.
 */
class NoRedirectTest {

    private HttpServer server;
    private final AtomicInteger internalHits = new AtomicInteger();

    @BeforeEach
    void start() throws Exception {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // Le faux apiserver : toute requête est redirigée vers la « cible interne ».
        this.server.createContext("/api", exchange -> {
            exchange.getResponseHeaders().add("Location", "/interne/secret");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        this.server.createContext("/interne", exchange -> {
            this.internalHits.incrementAndGet();
            byte[] body = "DONNEE-INTERNE".getBytes(StandardCharsets.UTF_8);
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
    @DisplayName("un apiserver qui répond 302 vers une adresse interne : la redirection n'est PAS suivie")
    void redirectIsNotFollowed() {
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

        DefaultKubernetesClientFactory factory = new DefaultKubernetesClientFactory();
        KubernetesClient client = factory.getKubernetesClientFromCache(target).block();
        String log;
        try {
            log = client.pods().inNamespace("graal-run").withName("pod-du-run").getLog();
        } catch (RuntimeException e) {
            log = null;
        } finally {
            client.close();
        }
        assertThat(this.internalHits).as("la cible de la redirection n'est jamais appelée").hasValue(0);
        assertThat(log).as("le corps de la cible ne revient pas à l'utilisateur").isNotEqualTo("DONNEE-INTERNE");
    }
}

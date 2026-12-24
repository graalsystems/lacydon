package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Debt 4 of {@code deploy/CLAUDE.md} (2026-10-06): the probe paths of {@code graal-api}
 * ({@code api.probePaths} of {@code deploy/graal/values.yaml}) were "not verified", the
 * monolith not existing when the chart wrote them. This test reads the chart and calls each
 * path on the REAL context, without token (the kubelet has none): 200 and {@code UP}, otherwise a
 * pod that the platform would never declare ready — or that it would kill in a loop.
 *
 * <p>2026-10-19: the probes target the MANAGEMENT port ({@code api.managementPort}, port named
 * {@code management} of the container), no longer the API one. The test therefore brings up the context with a
 * distinct management port (same properties as {@link ManagementPortContextTest}, shared context) and
 * calls the paths on THAT port.</p>
 */
@TestPropertySource(properties = "management.server.port=0")
class ChartProbePathsContextTest extends FullContextTest {

    @LocalManagementPort
    int managementPort;

    static Path chart(String... more) {
        // Surefire working directory: backend/app.
        return Path.of("..", "..", "deploy", "graal").resolve(Path.of("", more));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> apiValues() throws Exception {
        Path values = chart("values.yaml");
        assertThat(values).as("the deploy/graal chart, read from backend/app").exists();
        try (InputStream in = Files.newInputStream(values)) {
            Map<String, Object> root = new Yaml().load(in);
            return (Map<String, Object>) root.get("api");
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, String> chartProbePaths() throws Exception {
        return (Map<String, String>) apiValues().get("probePaths");
    }

    @Test
    @DisplayName("the chart's api.probePaths (startup, readiness, liveness): 200 UP, without a token, on the real context")
    void theChartProbePathsAnswer() throws Exception {
        Map<String, String> paths = chartProbePaths();
        assertThat(paths).containsOnlyKeys("startup", "readiness", "liveness");
        WebTestClient management = ManagementPortContextTest.managementClient(this.managementPort);
        paths.forEach((probe, path) -> {
            EntityExchangeResult<String> result = management.get().uri(path).exchange().expectBody(String.class).returnResult();
            assertThat(result.getStatus().value()).as("%s → %s: %s", probe, path, result.getResponseBody()).isEqualTo(200);
            assertThat(result.getResponseBody()).as("%s → %s", probe, path).contains("\"status\":\"UP\"");
        });
    }

    @Test
    @DisplayName("the chart's api.managementPort: set, distinct from api.port; all three probes target the port named `management`")
    void theChartProbesTargetTheManagementPort() throws Exception {
        Map<String, Object> api = apiValues();
        assertThat(api.get("managementPort")).as("api.managementPort").isInstanceOf(Integer.class);
        assertThat(api.get("managementPort")).as("api.managementPort ≠ api.port").isNotEqualTo(api.get("port"));
        String deployment = Files.readString(chart("templates", "api-deployment.yaml"));
        for (String probe : new String[]{"startupProbe", "readinessProbe", "livenessProbe"}) {
            int at = deployment.indexOf(probe + ":");
            assertThat(at).as(probe).isPositive();
            String block = deployment.substring(at, deployment.indexOf("failureThreshold", at));
            assertThat(block).as(probe).contains("port: management").doesNotContain("port: http");
        }
    }
}

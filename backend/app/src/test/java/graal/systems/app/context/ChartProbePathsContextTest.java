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
 * Dette 4 de {@code deploy/CLAUDE.md} (2026-10-06) : les chemins des sondes de {@code graal-api}
 * ({@code api.probePaths} de {@code deploy/graal/values.yaml}) étaient « non vérifiés », le
 * monolithe n'existant pas quand le chart les a écrits. Ce test lit le chart et appelle chaque
 * chemin sur le VRAI contexte, sans jeton (le kubelet n'en a pas) : 200 et {@code UP}, sinon un
 * pod que la plateforme ne déclarerait jamais prêt — ou qu'elle tuerait en boucle.
 *
 * <p>2026-10-19 : les sondes visent le port de GESTION ({@code api.managementPort}, port nommé
 * {@code management} du conteneur), plus celui de l'API. Le test monte donc le contexte avec un port
 * de gestion distinct (mêmes propriétés que {@link ManagementPortContextTest}, contexte partagé) et
 * appelle les chemins sur CE port.</p>
 */
@TestPropertySource(properties = "management.server.port=0")
class ChartProbePathsContextTest extends FullContextTest {

    @LocalManagementPort
    int managementPort;

    static Path chart(String... more) {
        // Répertoire de travail de surefire : backend/app.
        return Path.of("..", "..", "deploy", "graal").resolve(Path.of("", more));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> apiValues() throws Exception {
        Path values = chart("values.yaml");
        assertThat(values).as("le chart deploy/graal, lu depuis backend/app").exists();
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
    @DisplayName("api.probePaths (startup, readiness, liveness) du chart : 200 UP, sans jeton, sur le vrai contexte")
    void theChartProbePathsAnswer() throws Exception {
        Map<String, String> paths = chartProbePaths();
        assertThat(paths).containsOnlyKeys("startup", "readiness", "liveness");
        WebTestClient management = ManagementPortContextTest.managementClient(this.managementPort);
        paths.forEach((probe, path) -> {
            EntityExchangeResult<String> result = management.get().uri(path).exchange().expectBody(String.class).returnResult();
            assertThat(result.getStatus().value()).as("%s → %s : %s", probe, path, result.getResponseBody()).isEqualTo(200);
            assertThat(result.getResponseBody()).as("%s → %s", probe, path).contains("\"status\":\"UP\"");
        });
    }

    @Test
    @DisplayName("api.managementPort du chart : posé, distinct de api.port ; les trois sondes visent le port nommé `management`")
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

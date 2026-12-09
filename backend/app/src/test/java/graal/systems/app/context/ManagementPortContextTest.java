package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroups;
import org.springframework.boot.health.registry.ReactiveHealthContributorRegistry;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * L'actuator sur son PROPRE port (2026-10-19), comme en cluster : l'image pose
 * {@code GRAAL_MANAGEMENT_PORT=8081}, le chart {@code api.managementPort}. Ici un port libre
 * ({@code management.server.port=0}) sur le vrai contexte.
 *
 * <p>Ce que le port de gestion devait fermer : {@code /actuator/prometheus} était permitAll SUR LE
 * PORT DE L'API, et une installation sans console route {@code /} vers graal-api — les métriques
 * étaient publiques. Ce test tranche aussi ce qu'on ne pouvait que supposer : la chaîne Spring
 * Security WebFlux s'applique-t-elle au contexte ENFANT de gestion ? (Réponse mesurée : oui, voir
 * {@link #theSecurityChainAlsoGuardsTheManagementPort()}.)</p>
 *
 * <p>Mêmes propriétés que {@link ChartProbePathsContextTest} : un seul contexte supplémentaire pour
 * les deux (cache du TestContext).</p>
 */
@TestPropertySource(properties = "management.server.port=0")
class ManagementPortContextTest extends FullContextTest {

    @LocalServerPort
    int apiPort;

    @LocalManagementPort
    int managementPort;

    WebTestClient management;

    @BeforeEach
    void managementClient() {
        this.management = managementClient(this.managementPort);
    }

    static WebTestClient managementClient(int port) {
        return WebTestClient.bindToServer().baseUrl("http://localhost:" + port).responseTimeout(Duration.ofSeconds(30)).build();
    }

    private static EntityExchangeResult<String> get(WebTestClient client, String path) {
        return client.get().uri(path).exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("deux ports distincts : l'API et la gestion")
    void twoPorts() {
        assertThat(this.managementPort).isPositive().isNotEqualTo(this.apiPort);
    }

    @Test
    @DisplayName("port de l'API : /actuator/prometheus, health et info répondent 401 sans jeton, jamais 200")
    void theApiPortServesNoActuator() {
        for (String path : new String[]{"/actuator/prometheus", "/actuator/health", "/actuator/health/readiness", "/actuator/info"}) {
            EntityExchangeResult<String> result = get(this.client, path);
            // 401 : la chaîne ne reconnaît plus /actuator/** sur ce port (EndpointRequest suit le port de
            // gestion) et l'envoie dans anyExchange().authenticated(). Corps vide.
            assertThat(result.getStatus().value()).as("port API %s → %s", path, result.getResponseBody()).isEqualTo(401);
            assertThat(String.valueOf(result.getResponseBody())).as("port API %s", path).doesNotContain("jvm_memory");
        }
    }

    @Test
    @DisplayName("port de gestion : /actuator/prometheus 200 sans jeton (le vmagent n'en a pas)")
    void theManagementPortServesPrometheus() {
        EntityExchangeResult<String> result = get(this.management, "/actuator/prometheus");
        assertThat(result.getStatus().value()).as("%s", result.getResponseBody()).isEqualTo(200);
        assertThat(result.getResponseBody()).contains("jvm_memory");
    }

    @Test
    @DisplayName("port de gestion : liveness et readiness 200 UP sans jeton (le kubelet n'en a pas)")
    void theManagementPortServesTheProbes() {
        for (String path : new String[]{"/actuator/health/liveness", "/actuator/health/readiness"}) {
            EntityExchangeResult<String> result = get(this.management, path);
            assertThat(result.getStatus().value()).as("%s → %s", path, result.getResponseBody()).isEqualTo(200);
            assertThat(result.getResponseBody()).as(path).contains("\"status\":\"UP\"");
        }
    }

    @Test
    @DisplayName("port de gestion : /actuator/info porte build.version et le commit court, jamais le message")
    void infoCarriesBuildAndGit() {
        EntityExchangeResult<String> result = get(this.management, "/actuator/info");
        assertThat(result.getStatus().value()).as("%s", result.getResponseBody()).isEqualTo(200);
        String body = result.getResponseBody();
        assertThat(body).as("build-info du spring-boot-maven-plugin").contains("\"build\"").contains("\"version\"");
        assertThat(body).as("aucun message de commit").doesNotContain("\"message\"");
        // Le commit dépend d'un .git au build (failOnNoGitDirectory=false) : s'il est là, il est réduit.
        if (body.contains("\"git\"")) {
            assertThat(body).contains("\"commit\"").contains("\"id\"");
            assertThat(body).doesNotContain("\"user\"").doesNotContain("\"remote\"");
        }
    }

    @Test
    @DisplayName("git.properties (si le build avait un .git) : trois clés seulement — commit court, date, branche")
    void gitPropertiesCarryOnlyThreeKeys() throws Exception {
        var resource = getClass().getClassLoader().getResource("git.properties");
        if (resource == null) {
            return; // build sans .git : failOnNoGitDirectory=false, pas de fichier, pas de section git
        }
        java.util.Properties git = new java.util.Properties();
        try (var in = resource.openStream()) {
            git.load(in);
        }
        assertThat(git.stringPropertyNames()).containsOnly("git.commit.id.abbrev", "git.commit.time", "git.branch");
    }

    @Test
    @DisplayName("readiness = readinessState + r2dbc (la base), sans mail ni Keycloak ; l'indicateur r2dbc existe")
    void readinessIncludesTheDatabase() {
        HealthEndpointGroups groups = this.context.getBean(HealthEndpointGroups.class);
        var readiness = groups.get("readiness");
        assertThat(readiness).isNotNull();
        assertThat(readiness.isMember("readinessState")).isTrue();
        assertThat(readiness.isMember("r2dbc")).isTrue();
        assertThat(readiness.isMember("mail")).isFalse();
        assertThat(readiness.isMember("livenessState")).isFalse();
        // Le nom réel de l'indicateur dans Boot 4.1 : sans contributeur `r2dbc`, l'inclusion ne vérifierait rien.
        ReactiveHealthContributorRegistry registry = this.context.getBean(ReactiveHealthContributorRegistry.class);
        assertThat(registry.getContributor("r2dbc")).as("contributeur de santé r2dbc").isNotNull();
        // La liveness ne regarde JAMAIS une dépendance.
        assertThat(groups.get("liveness").isMember("r2dbc")).isFalse();
    }

    @Test
    @DisplayName("la chaîne de sécurité s'applique AUSSI au port de gestion : hors health/info/prometheus, 401")
    void theSecurityChainAlsoGuardsTheManagementPort() {
        // Un endpoint non exposé : 401 (chaîne appliquée, anyExchange().authenticated()) et non 404
        // (aucun filtre : le contexte enfant répondrait « pas de route »).
        EntityExchangeResult<String> result = get(this.management, "/actuator/env");
        assertThat(result.getStatus().value()).as("%s", result.getResponseBody()).isEqualTo(401);
        // Les en-têtes que pose Spring Security sur toute réponse de la chaîne.
        EntityExchangeResult<String> health = get(this.management, "/actuator/health/liveness");
        assertThat(health.getResponseHeaders().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
    }
}

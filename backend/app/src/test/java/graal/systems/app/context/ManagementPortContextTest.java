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
 * The actuator on its OWN port (2026-10-19), as in a cluster: the image sets
 * {@code GRAAL_MANAGEMENT_PORT=8081}, the chart {@code api.managementPort}. Here a free port
 * ({@code management.server.port=0}) on the real context.
 *
 * <p>What the management port had to close: {@code /actuator/prometheus} was permitAll ON THE
 * API PORT, and an installation without a console routes {@code /} to graal-api — the metrics
 * were public. This test also settles what could only be assumed: does the Spring
 * Security WebFlux chain apply to the management CHILD context? (Measured answer: yes, see
 * {@link #theSecurityChainAlsoGuardsTheManagementPort()}.)</p>
 *
 * <p>Same properties as {@link ChartProbePathsContextTest}: a single additional context for
 * both (TestContext cache).</p>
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
    @DisplayName("two distinct ports: the API and management")
    void twoPorts() {
        assertThat(this.managementPort).isPositive().isNotEqualTo(this.apiPort);
    }

    @Test
    @DisplayName("API port: /actuator/prometheus, health and info answer 401 without a token, never 200")
    void theApiPortServesNoActuator() {
        for (String path : new String[]{"/actuator/prometheus", "/actuator/health", "/actuator/health/readiness", "/actuator/info"}) {
            EntityExchangeResult<String> result = get(this.client, path);
            // 401: the chain no longer recognizes /actuator/** on this port (EndpointRequest follows the management
            // port) and sends it into anyExchange().authenticated(). Empty body.
            assertThat(result.getStatus().value()).as("port API %s → %s", path, result.getResponseBody()).isEqualTo(401);
            assertThat(String.valueOf(result.getResponseBody())).as("port API %s", path).doesNotContain("jvm_memory");
        }
    }

    @Test
    @DisplayName("management port: /actuator/prometheus 200 without a token (vmagent has none)")
    void theManagementPortServesPrometheus() {
        EntityExchangeResult<String> result = get(this.management, "/actuator/prometheus");
        assertThat(result.getStatus().value()).as("%s", result.getResponseBody()).isEqualTo(200);
        assertThat(result.getResponseBody()).contains("jvm_memory");
    }

    @Test
    @DisplayName("management port: liveness and readiness 200 UP without a token (the kubelet has none)")
    void theManagementPortServesTheProbes() {
        for (String path : new String[]{"/actuator/health/liveness", "/actuator/health/readiness"}) {
            EntityExchangeResult<String> result = get(this.management, path);
            assertThat(result.getStatus().value()).as("%s → %s", path, result.getResponseBody()).isEqualTo(200);
            assertThat(result.getResponseBody()).as(path).contains("\"status\":\"UP\"");
        }
    }

    @Test
    @DisplayName("management port: /actuator/info carries build.version and the short commit, never the message")
    void infoCarriesBuildAndGit() {
        EntityExchangeResult<String> result = get(this.management, "/actuator/info");
        assertThat(result.getStatus().value()).as("%s", result.getResponseBody()).isEqualTo(200);
        String body = result.getResponseBody();
        assertThat(body).as("build-info du spring-boot-maven-plugin").contains("\"build\"").contains("\"version\"");
        assertThat(body).as("no commit message").doesNotContain("\"message\"");
        // The commit depends on a .git at build time (failOnNoGitDirectory=false): if it is there, it is shortened.
        if (body.contains("\"git\"")) {
            assertThat(body).contains("\"commit\"").contains("\"id\"");
            assertThat(body).doesNotContain("\"user\"").doesNotContain("\"remote\"");
        }
    }

    @Test
    @DisplayName("git.properties (if the build had a .git): only three keys — short commit, date, branch")
    void gitPropertiesCarryOnlyThreeKeys() throws Exception {
        var resource = getClass().getClassLoader().getResource("git.properties");
        if (resource == null) {
            return; // build without .git: failOnNoGitDirectory=false, no file, no git section
        }
        java.util.Properties git = new java.util.Properties();
        try (var in = resource.openStream()) {
            git.load(in);
        }
        assertThat(git.stringPropertyNames()).containsOnly("git.commit.id.abbrev", "git.commit.time", "git.branch");
    }

    @Test
    @DisplayName("readiness = readinessState + r2dbc (the database), without mail or Keycloak; the r2dbc indicator exists")
    void readinessIncludesTheDatabase() {
        HealthEndpointGroups groups = this.context.getBean(HealthEndpointGroups.class);
        var readiness = groups.get("readiness");
        assertThat(readiness).isNotNull();
        assertThat(readiness.isMember("readinessState")).isTrue();
        assertThat(readiness.isMember("r2dbc")).isTrue();
        assertThat(readiness.isMember("mail")).isFalse();
        assertThat(readiness.isMember("livenessState")).isFalse();
        // The real name of the indicator in Boot 4.1: without an `r2dbc` contributor, the inclusion would check nothing.
        ReactiveHealthContributorRegistry registry = this.context.getBean(ReactiveHealthContributorRegistry.class);
        assertThat(registry.getContributor("r2dbc")).as("r2dbc health contributor").isNotNull();
        // Liveness NEVER looks at a dependency.
        assertThat(groups.get("liveness").isMember("r2dbc")).isFalse();
    }

    @Test
    @DisplayName("the security chain ALSO applies to the management port: outside health/info/prometheus, 401")
    void theSecurityChainAlsoGuardsTheManagementPort() {
        // A non-exposed endpoint: 401 (chain applied, anyExchange().authenticated()) and not 404
        // (no filter: the child context would answer "no route").
        EntityExchangeResult<String> result = get(this.management, "/actuator/env");
        assertThat(result.getStatus().value()).as("%s", result.getResponseBody()).isEqualTo(401);
        // The headers that Spring Security sets on every response of the chain.
        EntityExchangeResult<String> health = get(this.management, "/actuator/health/liveness");
        assertThat(health.getResponseHeaders().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
    }
}

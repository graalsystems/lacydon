package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.reactive.function.server.MockServerRequest;
import org.springframework.web.reactive.function.server.EntityResponse;
import org.springframework.web.reactive.function.server.ServerResponse;

import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code GET /api/v1/edge/install.sh} (lot E4): the agent runs as a POD on the site's k3s, image PINNED by
 * digest ({@code graal.edge.agent-image}); no more pip installation. The MQTT URL is rendered into the script.
 */
class EdgeInstallScriptTest {

    static final String IMAGE = "registry.example.com/graal/edge-agent@sha256:" + "0123456789abcdef".repeat(4);

    private static String render(String agentImage) {
        EdgeSettings settings = new EdgeSettings(true, "https://api.graal.example", "", "/", Duration.ofHours(24), Duration.ofSeconds(30),
                1 << 20, 10_000, Duration.ofHours(24), Duration.ofSeconds(2), Duration.ofMinutes(1), agentImage);
        EdgeHandler handler = new EdgeHandler(null, EdgeKeys.of(EdgeTestKeys.p256().getPrivate()), settings, null,
                new FreemarkerRenderer(Optional.empty()), java.time.Instant::now);
        ServerResponse response = handler.installScript(MockServerRequest.builder().build()).block();
        @SuppressWarnings("unchecked")
        String body = ((EntityResponse<String>) response).entity();
        return body;
    }

    @Test
    @DisplayName("DP-1: the default local policy names the PLATFORM's public project, never a registry written in the template")
    void thePolicyRegistriesComeFromTheConfiguration() {
        EdgeHandler handler = new EdgeHandler(null, EdgeKeys.of(EdgeTestKeys.p256().getPrivate()), EdgeSettings.defaults(), null, null,
                java.time.Instant::now);
        assertThat(handler.policyRegistries()).isEqualTo("[]");
        handler.setPublicImagePrefix("registry.example.com:5000/graal-runtime/");
        assertThat(handler.policyRegistries()).isEqualTo("[\"registry.example.com:5000/graal-runtime/\"]");
        for (String bad : new String[]{"x|y/", "r.example/a&b/", "r.example/$(id)/", "R.EXAMPLE/x/"}) {
            handler.setPublicImagePrefix(bad);
            assertThat(handler.policyRegistries()).as(bad).isEqualTo("[]");
        }
        String script = render(IMAGE);
        assertThat(script).contains("GRAAL_POLICY_REGISTRIES='[]'")
                .contains("    allowed_registries: []\n")
                .doesNotContain("registry.example.com/graal-runtime/");
    }

    @Test
    @DisplayName("pinned image: rendered into the script, with the MQTT URL; neither pip nor pipx")
    void thePinnedImageIsRendered() {
        String script = render(IMAGE);
        assertThat(script).startsWith("#!/bin/sh")
                .contains("GRAAL_EDGE_IMAGE_DEFAULT='" + IMAGE + "'")
                .contains("GRAAL_MQTT_URL='wss://api.graal.example/mqtt'")
                .contains("graal-edge-agent status")
                .doesNotContain("pip install").doesNotContain("pipx");
    }

    @Test
    @DisplayName("behind a proxy, NO_PROXY contains the node addresses: the apiserver reaches the kubelet directly (logs, exec)")
    void theNodeBypassesTheProxy() throws Exception {
        String script = render(IMAGE);
        assertThat(script).contains("node_ips=$(node_addresses)")
                .contains(".cluster.local${node_ips:+,$node_ips}${NO_PROXY:+,$NO_PROXY}");
        // The function, run on its own by sh: global IPv4 addresses and host name, without duplicate or empty line.
        int start = script.indexOf("node_addresses() {");
        int end = script.indexOf("\n}\n", start) + 3;
        Process sh = new ProcessBuilder("sh", "-c", script.substring(start, end) + "node_addresses").redirectErrorStream(true).start();
        String out = new String(sh.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
        assertThat(sh.waitFor()).isZero();
        assertThat(out).matches("[^,\\s]+(,[^,\\s]+)*");
    }

    /**
     * The wait loop for the agent's pod, run by sh with a fake {@code pod_field}: the pod's successive states
     * are read from a file, one per 3 s reading.
     */
    private static String waitLoop(String script, String states) throws Exception {
        int start = script.indexOf("  start_s=$(date +%s)");
        int end = script.indexOf("  ok \"agent pod started\"", start);
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("edge-wait");
        java.nio.file.Files.writeString(dir.resolve("states"), states.replace(' ', '\n') + "\n");
        String harness = String.join("\n",
                "die() { echo \"DIE: $*\"; exit 1; }",
                "ok() { echo \"OK: $*\"; }",
                "image_diagnostic() { echo diag; }",
                "PULL_TIMEOUT_S=300 NS_AGENT=graal-edge SELECTOR=x IMAGE=img",
                "n=1",
                "state() { s=$(sed -n \"${n}p\" " + dir.resolve("states") + "); echo \"${s:-Running}\"; }",
                "pod_field() { st=$(state); case \"$1\" in status.phase) [ \"$st\" = Running ] && echo Running || echo Pending ;;"
                        + " *reason) [ \"$st\" = Running ] || echo \"$st\" ;; *message) echo 'secret not found' ;; esac; }",
                "sleep() { n=$((n + 1)); }",
                script.substring(start, end),
                "ok \"agent pod started\"");
        Process sh = new ProcessBuilder("sh", "-c", harness).redirectErrorStream(true).start();
        String out = new String(sh.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
        sh.waitFor();
        return out;
    }

    @Test
    @DisplayName("transient CreateContainerConfigError (Secret not visible yet): the installation goes on; lasting 60 s: explicit stop")
    void aTransientConfigErrorDoesNotStopTheInstall() throws Exception {
        String script = render(IMAGE);
        // Proof against prod (2026-10-26): the first reading stopped everything, empty message.
        assertThat(waitLoop(script, "CreateContainerConfigError CreateContainerConfigError ContainerCreating Running"))
                .isEqualTo("OK: agent pod started");
        assertThat(waitLoop(script, "CreateContainerConfigError ".repeat(30).trim()))
                .startsWith("DIE: pod refused: secret not found");
    }

    /**
     * The rendered script's {@code wait_k3s}, run by sh: the node appears after {@code nodeAfter} readings
     * (-1: never).
     */
    private static String waitK3s(String script, int nodeAfter) throws Exception {
        int start = script.indexOf("wait_k3s() {");
        int end = script.indexOf("\n}\n", start) + 3;
        String harness = String.join("\n",
                "die() { echo \"DIE: $*\"; exit 1; }",
                "k3s_ready() { true; }",
                "K3S_TIMEOUT_S=30 n=0",
                "kctl() { case \"$1 $2\" in 'get nodes') [ " + nodeAfter + " -ge 0 ] && [ \"$n\" -ge " + nodeAfter + " ] && echo node/site ;;"
                        + " 'wait --for=condition=Ready') [ " + nodeAfter + " -ge 0 ] ;; esac; }",
                "sleep() { n=$((n + 1)); }",
                script.substring(start, end),
                "wait_k3s && echo 'OK: node ready'");
        Process sh = new ProcessBuilder("sh", "-c", harness).redirectErrorStream(true).start();
        String out = new String(sh.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
        sh.waitFor();
        return out;
    }

    @Test
    @DisplayName("fresh k3s: the apiserver answers before the node is registered — we wait for the node instead of failing")
    void theNodeIsAwaitedBeforeItsReadiness() throws Exception {
        String script = render(IMAGE);
        // Measured on a fast host (2026-10-27): `wait --all` on zero nodes gave up one second too early.
        assertThat(waitK3s(script, 2)).isEqualTo("OK: node ready");
        assertThat(waitK3s(script, -1)).startsWith("DIE: no k3s node registered");
    }

    /**
     * The rendered script's {@code detect_registry_mirror} then {@code write_registries}, run by sh: a fake
     * {@code fetch} answers {@code code} on {@code /v2/} with the {@code challenge} header; {@code existing} is the
     * content of a registries.yaml already there (null: absent). Output: the decision, then the file.
     */
    private static String mirror(String script, String option, String code, String challenge, String existing) throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("edge-mirror");
        java.nio.file.Path registries = dir.resolve("k3s/registries.yaml");
        if (existing != null) {
            java.nio.file.Files.createDirectories(registries.getParent());
            java.nio.file.Files.writeString(registries, existing);
        }
        java.nio.file.Files.writeString(dir.resolve("headers"), "HTTP/2 " + code + "\r\n" + challenge + "\r\n");
        StringBuilder functions = new StringBuilder();
        for (String name : new String[]{"detect_registry_mirror", "registries_yaml", "write_registries", "remove_registries"}) {
            int start = script.indexOf(name + "() {");
            functions.append(script, start, script.indexOf("\n}\n", start) + 3);
        }
        String harness = String.join("\n",
                "ok() { echo \"OK: $*\"; }",
                "warn() { echo \"WARN: $*\"; }",
                "fetch() { while [ $# -gt 0 ]; do [ \"$1\" = -D ] && { cp " + dir.resolve("headers") + " \"$2\"; shift; }; shift; done; echo " + code + "; }",
                "T=" + dir + " K3S_REGISTRIES=" + registries + " NO_REGISTRY_MIRROR=" + "off".equals(option),
                "GRAAL_API=https://api.graal.example/sub-path GRAAL_EDGE_IMAGE_DEFAULT='" + IMAGE + "'",
                functions.toString(),
                "detect_registry_mirror",
                "write_registries && echo WRITTEN || echo UNCHANGED",
                "[ \"$NO_REGISTRY_MIRROR\" = false ] || { remove_registries && echo REMOVED || true; }",
                "[ ! -f \"$K3S_REGISTRIES\" ] || cat \"$K3S_REGISTRIES\"");
        Process sh = new ProcessBuilder("sh", "-c", harness).redirectErrorStream(true).start();
        String out = new String(sh.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
        assertThat(sh.waitFor()).as(out).isZero();
        return out;
    }

    static final String RELAY = "www-authenticate: Bearer realm=\"https://api.graal.example/v2/_token\",service=\"harbor-registry\"";

    @Test
    @DisplayName("platform image relay detected on /v2/: registries.yaml written (before k3s), never the site's")
    void theRegistryRelayIsDetectedAndWritten() throws Exception {
        String script = render(IMAGE);
        assertThat(script).contains("--no-registry-mirror").contains("write_registries || true\n    install_k3s");
        // Public proof of 2026-10-27: without a relay, a site outside our network pulls nothing.
        assertThat(mirror(script, "auto", "401", RELAY, null))
                .contains("OK: images pulled through the platform: registry.example.com → https://api.graal.example")
                .contains("WRITTEN")
                .endsWith("mirrors:\n  \"registry.example.com\":\n    endpoint:\n      - \"https://api.graal.example\"");
        // Replayed identically: nothing for k3s to reread.
        String same = mirror(script, "auto", "401", RELAY, "# graal-edge: written by install.sh (ADR 0099). Delete this file to pull directly.\n"
                + "mirrors:\n  \"registry.example.com\":\n    endpoint:\n      - \"https://api.graal.example\"\n");
        assertThat(same).contains("UNCHANGED");
        // The site's file is never rewritten.
        assertThat(mirror(script, "auto", "401", RELAY, "mirrors: {}\n")).contains("WARN:").contains("UNCHANGED").endsWith("mirrors: {}");
    }

    @Test
    @DisplayName("without a relay (404, realm of another host) or --no-registry-mirror: no registries.yaml")
    void noRelayNoRegistries() throws Exception {
        String script = render(IMAGE);
        assertThat(mirror(script, "auto", "404", "", null)).isEqualTo("UNCHANGED");
        assertThat(mirror(script, "auto", "401",
                "www-authenticate: Bearer realm=\"https://registry.example.com/service/token\"", null)).isEqualTo("UNCHANGED");
        assertThat(mirror(script, "off", "401", RELAY, null)).isEqualTo("UNCHANGED");
        // --no-registry-mirror removes the mirror that graal had written, never the site's (security review).
        assertThat(mirror(script, "off", "401", RELAY, "# graal-edge: written by install.sh\nmirrors: {}\n"))
                .startsWith("UNCHANGED").contains("REMOVED").doesNotContain("mirrors:");
        assertThat(mirror(script, "off", "401", RELAY, "mirrors: {}\n")).isEqualTo("UNCHANGED\nmirrors: {}");
    }

    @Test
    @DisplayName("image without a digest, or shell characters: never rendered (the script will require --image)")
    void anUnpinnedImageIsNotRendered() {
        for (String bad : new String[]{"registry.example.com/graal/edge-agent:latest", "x@sha256:" + "a".repeat(63),
                "x'$(id)'@sha256:" + "a".repeat(64), "HARBOR/x@sha256:" + "a".repeat(64)}) {
            assertThat(EdgeSettings.validAgentImage(bad)).as(bad).isEmpty();
            assertThat(render(bad)).as(bad).contains("GRAAL_EDGE_IMAGE_DEFAULT=''");
        }
        assertThat(EdgeSettings.validAgentImage(IMAGE)).isEqualTo(IMAGE);
    }
}

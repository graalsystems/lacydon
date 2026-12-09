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
 * {@code GET /api/v1/edge/install.sh} (lot E4) : l'agent part en POD sur le k3s du site, image ÉPINGLÉE par
 * digest ({@code graal.edge.agent-image}) ; plus d'installation pip. L'URL MQTT est rendue au script.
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
    @DisplayName("DP-1 : la politique locale par défaut nomme le projet public de la PLATEFORME, jamais un registre écrit dans le gabarit")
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
    @DisplayName("image épinglée : rendue au script, avec l'URL MQTT ; ni pip ni pipx")
    void thePinnedImageIsRendered() {
        String script = render(IMAGE);
        assertThat(script).startsWith("#!/bin/sh")
                .contains("GRAAL_EDGE_IMAGE_DEFAULT='" + IMAGE + "'")
                .contains("GRAAL_MQTT_URL='wss://api.graal.example/mqtt'")
                .contains("graal-edge-agent status")
                .doesNotContain("pip install").doesNotContain("pipx");
    }

    @Test
    @DisplayName("derrière un proxy, NO_PROXY contient les adresses du nœud : l'apiserver joint le kubelet en direct (logs, exec)")
    void theNodeBypassesTheProxy() throws Exception {
        String script = render(IMAGE);
        assertThat(script).contains("node_ips=$(node_addresses)")
                .contains(".cluster.local${node_ips:+,$node_ips}${NO_PROXY:+,$NO_PROXY}");
        // La fonction, exécutée seule par sh : adresses IPv4 globales et nom d'hôte, sans doublon ni ligne vide.
        int start = script.indexOf("node_addresses() {");
        int end = script.indexOf("\n}\n", start) + 3;
        Process sh = new ProcessBuilder("sh", "-c", script.substring(start, end) + "node_addresses").redirectErrorStream(true).start();
        String out = new String(sh.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
        assertThat(sh.waitFor()).isZero();
        assertThat(out).matches("[^,\\s]+(,[^,\\s]+)*");
    }

    /**
     * La boucle d'attente du pod de l'agent, exécutée par sh avec un faux {@code pod_field} : les états
     * successifs du pod sont lus dans un fichier, un par relevé de 3 s.
     */
    private static String waitLoop(String script, String states) throws Exception {
        int start = script.indexOf("  start_s=$(date +%s)");
        int end = script.indexOf("  ok \"pod de l'agent démarré\"", start);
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
                        + " *reason) [ \"$st\" = Running ] || echo \"$st\" ;; *message) echo 'secret introuvable' ;; esac; }",
                "sleep() { n=$((n + 1)); }",
                script.substring(start, end),
                "ok \"pod de l'agent démarré\"");
        Process sh = new ProcessBuilder("sh", "-c", harness).redirectErrorStream(true).start();
        String out = new String(sh.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
        sh.waitFor();
        return out;
    }

    @Test
    @DisplayName("CreateContainerConfigError passager (Secret pas encore visible) : l'installation continue ; durable 60 s : arrêt nommé")
    void aTransientConfigErrorDoesNotStopTheInstall() throws Exception {
        String script = render(IMAGE);
        // Preuve contre la prod (2026-10-26) : le premier relevé arrêtait tout, message vide.
        assertThat(waitLoop(script, "CreateContainerConfigError CreateContainerConfigError ContainerCreating Running"))
                .isEqualTo("OK: pod de l'agent démarré");
        assertThat(waitLoop(script, "CreateContainerConfigError ".repeat(30).trim()))
                .startsWith("DIE: pod refusé : secret introuvable");
    }

    /** {@code wait_k3s} du script rendu, exécutée par sh : le nœud apparaît après {@code nodeAfter} relevés (-1 : jamais). */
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
                "wait_k3s && echo 'OK: nœud prêt'");
        Process sh = new ProcessBuilder("sh", "-c", harness).redirectErrorStream(true).start();
        String out = new String(sh.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
        sh.waitFor();
        return out;
    }

    @Test
    @DisplayName("k3s neuf : l'apiserver répond avant que le nœud ne soit enregistré — on attend le nœud au lieu d'échouer")
    void theNodeIsAwaitedBeforeItsReadiness() throws Exception {
        String script = render(IMAGE);
        // Mesuré sur un hôte rapide (2026-10-27) : `wait --all` sur zéro nœud abandonnait une seconde trop tôt.
        assertThat(waitK3s(script, 2)).isEqualTo("OK: nœud prêt");
        assertThat(waitK3s(script, -1)).startsWith("DIE: aucun nœud k3s enregistré");
    }

    /**
     * {@code detect_registry_mirror} puis {@code write_registries} du script rendu, exécutées par sh : un faux
     * {@code fetch} répond {@code code} sur {@code /v2/} avec l'en-tête {@code challenge} ; {@code existing} est le
     * contenu d'un registries.yaml déjà là (null : absent). Sortie : la décision, puis le fichier.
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
                "GRAAL_API=https://api.graal.example/sous-chemin GRAAL_EDGE_IMAGE_DEFAULT='" + IMAGE + "'",
                functions.toString(),
                "detect_registry_mirror",
                "write_registries && echo ÉCRIT || echo INCHANGÉ",
                "[ \"$NO_REGISTRY_MIRROR\" = false ] || { remove_registries && echo RETIRÉ || true; }",
                "[ ! -f \"$K3S_REGISTRIES\" ] || cat \"$K3S_REGISTRIES\"");
        Process sh = new ProcessBuilder("sh", "-c", harness).redirectErrorStream(true).start();
        String out = new String(sh.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
        assertThat(sh.waitFor()).as(out).isZero();
        return out;
    }

    static final String RELAY = "www-authenticate: Bearer realm=\"https://api.graal.example/v2/_token\",service=\"harbor-registry\"";

    @Test
    @DisplayName("relais d'images de la plateforme détecté sur /v2/ : registries.yaml écrit (avant k3s), jamais celui du site")
    void theRegistryRelayIsDetectedAndWritten() throws Exception {
        String script = render(IMAGE);
        assertThat(script).contains("--no-registry-mirror").contains("write_registries || true\n    install_k3s");
        // Preuve publique du 2026-10-27 : sans relais, un site hors de notre réseau ne tire rien.
        assertThat(mirror(script, "auto", "401", RELAY, null))
                .contains("OK: images tirées par la plateforme : registry.example.com → https://api.graal.example")
                .contains("ÉCRIT")
                .endsWith("mirrors:\n  \"registry.example.com\":\n    endpoint:\n      - \"https://api.graal.example\"");
        // Rejoué à l'identique : rien à relire pour k3s.
        String same = mirror(script, "auto", "401", RELAY, "# graal-edge : écrit par install.sh (ADR 0099). Supprimer ce fichier pour tirer en direct.\n"
                + "mirrors:\n  \"registry.example.com\":\n    endpoint:\n      - \"https://api.graal.example\"\n");
        assertThat(same).contains("INCHANGÉ");
        // Le fichier du site n'est jamais réécrit.
        assertThat(mirror(script, "auto", "401", RELAY, "mirrors: {}\n")).contains("WARN:").contains("INCHANGÉ").endsWith("mirrors: {}");
    }

    @Test
    @DisplayName("sans relais (404, realm d'un autre hôte) ou --no-registry-mirror : aucun registries.yaml")
    void noRelayNoRegistries() throws Exception {
        String script = render(IMAGE);
        assertThat(mirror(script, "auto", "404", "", null)).isEqualTo("INCHANGÉ");
        assertThat(mirror(script, "auto", "401",
                "www-authenticate: Bearer realm=\"https://registry.example.com/service/token\"", null)).isEqualTo("INCHANGÉ");
        assertThat(mirror(script, "off", "401", RELAY, null)).isEqualTo("INCHANGÉ");
        // --no-registry-mirror retire le miroir que graal avait écrit, jamais celui du site (revue sécurité).
        assertThat(mirror(script, "off", "401", RELAY, "# graal-edge : écrit par install.sh\nmirrors: {}\n"))
                .startsWith("INCHANGÉ").contains("RETIRÉ").doesNotContain("mirrors:");
        assertThat(mirror(script, "off", "401", RELAY, "mirrors: {}\n")).isEqualTo("INCHANGÉ\nmirrors: {}");
    }

    @Test
    @DisplayName("image sans digest, ou caractères shell : jamais rendue (le script exigera --image)")
    void anUnpinnedImageIsNotRendered() {
        for (String bad : new String[]{"registry.example.com/graal/edge-agent:latest", "x@sha256:" + "a".repeat(63),
                "x'$(id)'@sha256:" + "a".repeat(64), "HARBOR/x@sha256:" + "a".repeat(64)}) {
            assertThat(EdgeSettings.validAgentImage(bad)).as(bad).isEmpty();
            assertThat(render(bad)).as(bad).contains("GRAAL_EDGE_IMAGE_DEFAULT=''");
        }
        assertThat(EdgeSettings.validAgentImage(IMAGE)).isEqualTo(IMAGE);
    }
}

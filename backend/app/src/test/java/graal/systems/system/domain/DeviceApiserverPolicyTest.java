package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Revue sécurité du 2026-10-01, point 2 : le kubeconfig d'un device ne doit pas faire de graal-api
 * une sonde SSRF. Un test par refus.
 */
class DeviceApiserverPolicyTest {

    private final DeviceApiserverPolicy policy =
            new DeviceApiserverPolicy("10.75.0.0/24, 127.0.0.0/8, 169.254.0.0/16, 10.42.0.0/16, 10.43.0.0/16, fd00::/8",
                    "10.42.0.0/16,10.43.0.0/16");

    static String kubeconfig(String server, boolean ca) {
        String yaml = """
                apiVersion: v1
                kind: Config
                clusters:
                  - name: device
                    cluster:
                      server: %s
                %s
                users: [{name: graal, user: {token: jeton-de-test}}]
                contexts: [{name: device, context: {cluster: device, user: graal, namespace: graal-run}}]
                current-context: device
                """.formatted(server, ca ? "      certificate-authority-data: Zm9v" : "");
        return "base64:" + Base64.getEncoder().encodeToString(yaml.getBytes());
    }

    @Test
    @DisplayName("apiserver du device en https, CA présente, adresse WireGuard déclarée (IPv4 ou IPv6 littérale) : accepté")
    void accepted() {
        assertThat(this.policy.violation(kubeconfig("https://10.75.0.2:6443", true))).isEmpty();
        assertThat(this.policy.violation(kubeconfig("https://[fd00::2]:6443", true))).isEmpty();
    }

    @Test
    @DisplayName("revue N2 : un NOM d'hôte est refusé, même s'il résoudrait dans la liste blanche (rebinding DNS)")
    void hostNameRefused() {
        assertThat(this.policy.violation(kubeconfig("https://device.wg:6443", true)))
                .hasValueSatisfying(r -> assertThat(r).contains("IP literal"));
        assertThat(this.policy.violation(kubeconfig("https://localhost:6443", true)))
                .hasValueSatisfying(r -> assertThat(r).contains("IP literal"));
    }

    @Test
    @DisplayName("revue N2 : notations détournées — décimale, hexadécimale, IPv4 encapsulée dans l'IPv6 — refusées")
    void obfuscatedNotationsRefused() {
        for (String server : new String[]{"https://3232235777:6443", "https://0x7f000001:6443", "https://2130706433",
                "https://[::ffff:10.75.0.2]:6443", "https://[::ffff:127.0.0.1]:6443", "https://[::10.75.0.2]:6443",
                "https://010.075.000.002:6443"}) {
            assertThat(this.policy.violation(kubeconfig(server, true))).as(server).isPresent();
        }
        assertThat(DeviceApiserverPolicy.ipLiteral("::ffff:10.75.0.2")).isEmpty();
        assertThat(DeviceApiserverPolicy.ipLiteral("3232235777")).isEmpty();
        assertThat(DeviceApiserverPolicy.ipLiteral("10.75.0.2")).isPresent();
        assertThat(DeviceApiserverPolicy.ipLiteral("fd00::2")).isPresent();
    }

    @Test
    @DisplayName("http:// refusé")
    void httpRefused() {
        assertThat(this.policy.violation(kubeconfig("http://10.75.0.2:6443", true))).hasValueSatisfying(r -> assertThat(r).contains("https"));
    }

    @Test
    @DisplayName("sans certificate-authority-data : refusé")
    void caRequired() {
        assertThat(this.policy.violation(kubeconfig("https://10.75.0.2:6443", false)))
                .hasValueSatisfying(r -> assertThat(r).contains("certificate-authority-data"));
    }

    @Test
    @DisplayName("liste blanche vide (défaut) : tout est refusé, la propriété est nommée")
    void emptyAllowlistRefusesEverything() {
        DeviceApiserverPolicy defaults = new DeviceApiserverPolicy("", "10.42.0.0/16,10.43.0.0/16");
        assertThat(defaults.violation(kubeconfig("https://10.75.0.2:6443", true)))
                .hasValueSatisfying(r -> assertThat(r).contains("graal.devices.allowed-apiserver-cidrs is empty"));
    }

    @Test
    @DisplayName("hors de la liste blanche : refusé (balayage du réseau interne)")
    void outsideAllowlist() {
        assertThat(this.policy.violation(kubeconfig("https://10.20.30.40:6443", true)))
                .hasValueSatisfying(r -> assertThat(r).contains("outside"));
    }

    @Test
    @DisplayName("bouclage refusé même s'il est en liste blanche, IPv4 et IPv6")
    void loopbackRefused() {
        assertThat(this.policy.violation(kubeconfig("https://127.0.0.1:8080", true))).hasValueSatisfying(r -> assertThat(r).contains("loopback"));
        assertThat(this.policy.violation(kubeconfig("https://[::1]:6443", true))).hasValueSatisfying(r -> assertThat(r).contains("loopback"));
    }

    @Test
    @DisplayName("link-local (métadonnées du nuage 169.254.169.254) refusé")
    void linkLocalRefused() {
        assertThat(this.policy.violation(kubeconfig("https://169.254.169.254", true))).hasValueSatisfying(r -> assertThat(r).contains("link-local"));
        assertThat(this.policy.violation(kubeconfig("https://[fe80::1]:6443", true))).hasValueSatisfying(r -> assertThat(r).contains("link-local"));
    }

    @Test
    @DisplayName("CIDR pods et services de la plateforme refusés (low-code, Keycloak, graal-api…)")
    void platformCidrsRefused() {
        assertThat(this.policy.violation(kubeconfig("https://10.42.1.7:6443", true))).hasValueSatisfying(r -> assertThat(r).contains("forbidden-cidrs"));
        assertThat(this.policy.violation(kubeconfig("https://10.43.0.10:443", true))).hasValueSatisfying(r -> assertThat(r).contains("forbidden-cidrs"));
    }

    @Test
    @DisplayName("hôte qui ne se résout pas, kubeconfig sans cluster, exec-plugin : refusés")
    void otherRefusals() {
        assertThat(this.policy.violation(kubeconfig("https://inconnu.invalid:6443", true))).isPresent();
        assertThat(this.policy.violation("base64:" + Base64.getEncoder().encodeToString("apiVersion: v1\nkind: Config\n".getBytes())))
                .hasValueSatisfying(r -> assertThat(r).contains("no cluster"));
        assertThat(this.policy.violation("users: [{name: x, user: {exec: {command: id}}}]")).hasValueSatisfying(r -> assertThat(r).contains("exec"));
    }
}

package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 LAYER4
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** R0.4 (revue du 2026-09-28) : ce qu'un kubeconfig d'infrastructure a le droit de contenir. */
class KubeconfigPolicyTest {

    private static final String SAFE = """
            apiVersion: v1
            kind: Config
            clusters:
              - name: k3d
                cluster:
                  server: https://k3d-graal-serverlb:6443
                  certificate-authority-data: TFMwdExTMUNSVWRKVGlCRFJWSlVTVVpKUTBGVVJTMHRMUzB0Q2c9PQ==
            users:
              - name: graal-api
                user:
                  token: redacted
                  client-certificate-data: QUJD
                  client-key-data: QUJD
            contexts:
              - name: k3d
                context: {cluster: k3d, user: graal-api}
            current-context: k3d
            """;

    @Test
    @DisplayName("un kubeconfig en ligne, en clair ou en base64:, est accepte tel quel")
    void aSafeInlineKubeconfigIsAccepted() {
        assertThat(KubeconfigPolicy.violation(SAFE)).isEmpty();
        String b64 = "base64:" + Base64.getEncoder().encodeToString(SAFE.getBytes(StandardCharsets.UTF_8));
        assertThat(KubeconfigPolicy.violation(b64)).isEmpty();
        assertThat(KubeconfigPolicy.requireAllowed(b64)).isEqualTo(SAFE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"exec", "auth-provider", "tokenFile", "client-certificate", "client-key", "certificate-authority"})
    @DisplayName("exec-plugin, auth-provider et references a un fichier local sont refuses")
    void forbiddenFieldsAreRefused(String field) {
        String kubeconfig = """
                apiVersion: v1
                users:
                  - name: u
                    user:
                      %s: {command: /bin/sh}
                """.formatted(field);
        assertThat(KubeconfigPolicy.violation(kubeconfig)).hasValueSatisfying(r -> assertThat(r).contains(field));
    }

    @Test
    @DisplayName("la verification porte sur les cles PARSEES : un echappement ou un style JSON ne la contourne pas")
    void escapesAndFlowStyleDoNotBypassTheCheck() {
        assertThat(KubeconfigPolicy.violation("{\"users\": [{\"user\": {\"e\\x78ec\": {\"command\": \"id\"}}}]}")).isPresent();
        assertThat(KubeconfigPolicy.violation("users: [{user: {EXEC: {command: id}}}]")).isPresent();
        String b64 = "base64:" + Base64.getEncoder().encodeToString(
                "users: [{user: {auth-provider: {name: gcp}}}]".getBytes(StandardCharsets.UTF_8));
        assertThat(KubeconfigPolicy.violation(b64)).isPresent();
        // Un second document ne cache rien non plus.
        assertThat(KubeconfigPolicy.violation(SAFE + "---\nusers: [{user: {exec: {command: id}}}]\n")).isPresent();
    }

    @Test
    @DisplayName("revue du 2026-09-29 : proxy-url est refuse")
    void aProxyUrlIsRefused() {
        String kubeconfig = SAFE.replace("server: https://k3d-graal-serverlb:6443",
                "server: https://k3d-graal-serverlb:6443\n      proxy-url: http://attacker.example:3128");
        assertThat(KubeconfigPolicy.violation(kubeconfig)).hasValueSatisfying(r -> assertThat(r).contains("proxy-url"));
    }

    @Test
    @DisplayName("revue du 2026-09-29 : insecure-skip-tls-verify: true est refuse, false reste permis")
    void insecureSkipTlsVerifyTrueIsRefused() {
        String insecure = SAFE.replace("server: https://k3d-graal-serverlb:6443",
                "server: https://k3d-graal-serverlb:6443\n      insecure-skip-tls-verify: true");
        assertThat(KubeconfigPolicy.violation(insecure)).hasValueSatisfying(r -> assertThat(r).contains("insecure-skip-tls-verify"));
        assertThat(KubeconfigPolicy.violation(insecure.replace("insecure-skip-tls-verify: true", "insecure-skip-tls-verify: \"TRUE\"")))
                .isPresent();
        assertThat(KubeconfigPolicy.violation(insecure.replace("insecure-skip-tls-verify: true", "insecure-skip-tls-verify: false")))
                .isEmpty();
    }

    @Test
    @DisplayName("revue du 2026-09-29 : cle dupliquee, cle non chaine et etiquette explicite !! sont refusees")
    void duplicatesNonStringKeysAndExplicitTagsAreRefused() {
        // Une cle dupliquee : le parseur garde la derniere, un relecteur humain lit la premiere.
        assertThat(KubeconfigPolicy.violation("users:\n  - name: u\n    user: {token: a}\nusers:\n  - name: v\n")).isPresent();
        // Des cles qui ne sont pas des chaines.
        assertThat(KubeconfigPolicy.violation("apiVersion: v1\n1: x\n")).isPresent();
        assertThat(KubeconfigPolicy.violation("apiVersion: v1\ntrue: x\n")).isPresent();
        // Des etiquettes explicites, standard ou locales.
        assertThat(KubeconfigPolicy.violation("apiVersion: !!str v1\n")).isPresent();
        assertThat(KubeconfigPolicy.violation("apiVersion: v1\nusers: !!seq []\n")).isPresent();
        assertThat(KubeconfigPolicy.violation("apiVersion: v1\ndata: !!binary aGVsbG8=\n")).isPresent();
        assertThat(KubeconfigPolicy.violation("apiVersion: v1\nx: !local y\n")).isPresent();
        // Et le kubeconfig sain reste accepte.
        assertThat(KubeconfigPolicy.violation(SAFE)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"file:/etc/passwd", "classpath:application.yml", "http://169.254.169.254/latest/meta-data",
            "${GRAAL_SECRETS_SALT_KEY}", "/etc/passwd", "", "   "})
    @DisplayName("un emplacement de ressource ou une interpolation n'est pas un kubeconfig : refuse, jamais resolu")
    void locationsAndPlaceholdersAreRefused(String value) {
        assertThat(KubeconfigPolicy.violation(value)).isPresent();
        assertThatThrownBy(() -> KubeconfigPolicy.requireAllowed(value))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("Kubeconfig refused");
    }
}

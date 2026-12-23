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

/** R0.4 (review of 2026-09-28): what an infrastructure kubeconfig is allowed to contain. */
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
    @DisplayName("an inline kubeconfig, in clear text or base64:, is accepted as is")
    void aSafeInlineKubeconfigIsAccepted() {
        assertThat(KubeconfigPolicy.violation(SAFE)).isEmpty();
        String b64 = "base64:" + Base64.getEncoder().encodeToString(SAFE.getBytes(StandardCharsets.UTF_8));
        assertThat(KubeconfigPolicy.violation(b64)).isEmpty();
        assertThat(KubeconfigPolicy.requireAllowed(b64)).isEqualTo(SAFE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"exec", "auth-provider", "tokenFile", "client-certificate", "client-key", "certificate-authority"})
    @DisplayName("exec-plugin, auth-provider and references to a local file are refused")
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
    @DisplayName("the check is on the PARSED keys: an escape or a JSON style does not bypass it")
    void escapesAndFlowStyleDoNotBypassTheCheck() {
        assertThat(KubeconfigPolicy.violation("{\"users\": [{\"user\": {\"e\\x78ec\": {\"command\": \"id\"}}}]}")).isPresent();
        assertThat(KubeconfigPolicy.violation("users: [{user: {EXEC: {command: id}}}]")).isPresent();
        String b64 = "base64:" + Base64.getEncoder().encodeToString(
                "users: [{user: {auth-provider: {name: gcp}}}]".getBytes(StandardCharsets.UTF_8));
        assertThat(KubeconfigPolicy.violation(b64)).isPresent();
        // A second document hides nothing either.
        assertThat(KubeconfigPolicy.violation(SAFE + "---\nusers: [{user: {exec: {command: id}}}]\n")).isPresent();
    }

    @Test
    @DisplayName("review of 2026-09-29: proxy-url is refused")
    void aProxyUrlIsRefused() {
        String kubeconfig = SAFE.replace("server: https://k3d-graal-serverlb:6443",
                "server: https://k3d-graal-serverlb:6443\n      proxy-url: http://attacker.example:3128");
        assertThat(KubeconfigPolicy.violation(kubeconfig)).hasValueSatisfying(r -> assertThat(r).contains("proxy-url"));
    }

    @Test
    @DisplayName("review of 2026-09-29: insecure-skip-tls-verify: true is refused, false remains allowed")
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
    @DisplayName("review of 2026-09-29: duplicate key, non-string key and explicit !! tag are refused")
    void duplicatesNonStringKeysAndExplicitTagsAreRefused() {
        // A duplicate key: the parser keeps the last one, a human reviewer reads the first.
        assertThat(KubeconfigPolicy.violation("users:\n  - name: u\n    user: {token: a}\nusers:\n  - name: v\n")).isPresent();
        // Keys that are not strings.
        assertThat(KubeconfigPolicy.violation("apiVersion: v1\n1: x\n")).isPresent();
        assertThat(KubeconfigPolicy.violation("apiVersion: v1\ntrue: x\n")).isPresent();
        // Explicit labels, standard or local.
        assertThat(KubeconfigPolicy.violation("apiVersion: !!str v1\n")).isPresent();
        assertThat(KubeconfigPolicy.violation("apiVersion: v1\nusers: !!seq []\n")).isPresent();
        assertThat(KubeconfigPolicy.violation("apiVersion: v1\ndata: !!binary aGVsbG8=\n")).isPresent();
        assertThat(KubeconfigPolicy.violation("apiVersion: v1\nx: !local y\n")).isPresent();
        // And the healthy kubeconfig remains accepted.
        assertThat(KubeconfigPolicy.violation(SAFE)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"file:/etc/passwd", "classpath:application.yml", "http://169.254.169.254/latest/meta-data",
            "${GRAAL_SECRETS_SALT_KEY}", "/etc/passwd", "", "   "})
    @DisplayName("a resource location or an interpolation is not a kubeconfig: refused, never resolved")
    void locationsAndPlaceholdersAreRefused(String value) {
        assertThat(KubeconfigPolicy.violation(value)).isPresent();
        assertThatThrownBy(() -> KubeconfigPolicy.requireAllowed(value))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("Kubeconfig refused");
    }
}

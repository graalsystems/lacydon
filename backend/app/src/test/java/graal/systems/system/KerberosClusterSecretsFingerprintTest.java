package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import graal.systems.k8s.NamespaceUtils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Security review of #954 (ADR 0114, lot K3), minor 2: the rule "namespace for this infrastructure only"
 * compares the (cluster, namespace) pair. The cluster = the plaintext fingerprint of the apiserver URL of the
 * CURRENT context; never the URL itself; and the refusal no longer counts another tenant's infrastructures
 * (oracle).
 */
class KerberosClusterSecretsFingerprintTest {

    private static final String KUBECONFIG = """
            apiVersion: v1
            kind: Config
            clusters:
              - name: a
                cluster:
                  server: https://API.Client-A.example:6443/
              - name: b
                cluster:
                  server: https://api.client-b.example:6443
            contexts:
              - name: ctx-a
                context: {cluster: a, user: u}
              - name: ctx-b
                context: {cluster: b, user: u}
            current-context: ctx-a
            users:
              - name: u
                user: {token: token-dummy}
            """;

    private static KubernetesTarget target(String mode, String kubeconfig, String context) {
        KubernetesTarget t = new KubernetesTarget();
        t.setMode(mode);
        t.setKubeconfig(kubeconfig);
        t.setContext(context);
        t.setNamespace("team-client");
        return t;
    }

    @Test
    @DisplayName("fingerprint: in-cluster; sha256 of the URL of the current context (ignoring case and trailing “/”), never the URL; base64 read")
    void fingerprint() {
        assertThat(KerberosClusterSecrets.clusterFingerprint(target("in-cluster", null, null))).isEqualTo("in-cluster");
        assertThat(KerberosClusterSecrets.clusterFingerprint(target("frompod", null, null))).isEqualTo("in-cluster");
        String a = KerberosClusterSecrets.clusterFingerprint(target("kubeconfig", KUBECONFIG, null));
        assertThat(a).startsWith("sha256:").hasSize(7 + 64).doesNotContain("client-a");
        // Same apiserver written differently: same fingerprint; another context: another one.
        String sameServer = KUBECONFIG.replace("https://API.Client-A.example:6443/", "https://api.client-a.example:6443");
        assertThat(KerberosClusterSecrets.clusterFingerprint(target("kubeconfig", sameServer, null))).isEqualTo(a);
        String b = KerberosClusterSecrets.clusterFingerprint(target("kubeconfig", KUBECONFIG, "ctx-b"));
        assertThat(b).startsWith("sha256:").isNotEqualTo(a);
        String encoded = "base64:" + Base64.getEncoder().encodeToString(KUBECONFIG.getBytes(StandardCharsets.UTF_8));
        assertThat(KerberosClusterSecrets.clusterFingerprint(target("kubeconfig", encoded, null))).isEqualTo(a);
        // Unreadable, no kubeconfig, other target: unknown (null), hence "same cluster" out of caution.
        assertThat(KerberosClusterSecrets.clusterFingerprint(target("kubeconfig", "not: [yaml", null))).isNull();
        assertThat(KerberosClusterSecrets.clusterFingerprint(target("kubeconfig", null, null))).isNull();
        assertThat(KerberosClusterSecrets.clusterFingerprint(null)).isNull();
        assertThat(KerberosClusterSecrets.sameCluster(a, a)).isTrue();
        assertThat(KerberosClusterSecrets.sameCluster(a, b)).isFalse();
        assertThat(KerberosClusterSecrets.sameCluster(null, b)).isTrue();
        assertThat(KerberosClusterSecrets.sameCluster(a, null)).isTrue();
    }

    @Test
    @DisplayName("refusal: another tenant on the same (cluster, namespace) → neither account nor name; the same tenant → the account")
    void sharingMessages() {
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId("infra-a");
        infrastructure.setType("private");
        infrastructure.setTarget(target("kubeconfig", KUBECONFIG, null));
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        Tenant tenant = new Tenant();
        assertThat(KerberosClusterSecrets.placementProblem(tenant, infrastructure, namespaces, KerberosClusterSecrets.NamespaceSharing.NONE)).isNull();
        String other = KerberosClusterSecrets.placementProblem(tenant, infrastructure, namespaces, new KerberosClusterSecrets.NamespaceSharing(2, 1));
        assertThat(other).contains("is not exclusive to it on its cluster").doesNotContainPattern("\\d other");
        String same = KerberosClusterSecrets.placementProblem(tenant, infrastructure, namespaces, new KerberosClusterSecrets.NamespaceSharing(2, 0));
        assertThat(same).contains("also the namespace of 2 other infrastructure(s) of the tenant on the same cluster");
    }
}

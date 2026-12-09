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
 * Revue sécurité de #954 (ADR 0114, lot K3), mineur 2 : la règle « namespace à cette seule infrastructure » compare le
 * couple (cluster, namespace). Le cluster = l'empreinte en clair de l'URL de l'apiserver du contexte COURANT ; jamais
 * l'URL elle-même ; et le refus ne compte plus les infrastructures d'un autre locataire (oracle).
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
                user: {token: jeton-factice}
            """;

    private static KubernetesTarget target(String mode, String kubeconfig, String context) {
        KubernetesTarget t = new KubernetesTarget();
        t.setMode(mode);
        t.setKubeconfig(kubeconfig);
        t.setContext(context);
        t.setNamespace("equipe-client");
        return t;
    }

    @Test
    @DisplayName("empreinte : in-cluster ; sha256 de l'URL du contexte courant (sans casse ni « / » final), jamais l'URL ; base64 lu")
    void fingerprint() {
        assertThat(KerberosClusterSecrets.clusterFingerprint(target("in-cluster", null, null))).isEqualTo("in-cluster");
        assertThat(KerberosClusterSecrets.clusterFingerprint(target("frompod", null, null))).isEqualTo("in-cluster");
        String a = KerberosClusterSecrets.clusterFingerprint(target("kubeconfig", KUBECONFIG, null));
        assertThat(a).startsWith("sha256:").hasSize(7 + 64).doesNotContain("client-a");
        // Même apiserver écrit autrement : même empreinte ; un autre contexte : une autre.
        String sameServer = KUBECONFIG.replace("https://API.Client-A.example:6443/", "https://api.client-a.example:6443");
        assertThat(KerberosClusterSecrets.clusterFingerprint(target("kubeconfig", sameServer, null))).isEqualTo(a);
        String b = KerberosClusterSecrets.clusterFingerprint(target("kubeconfig", KUBECONFIG, "ctx-b"));
        assertThat(b).startsWith("sha256:").isNotEqualTo(a);
        String encoded = "base64:" + Base64.getEncoder().encodeToString(KUBECONFIG.getBytes(StandardCharsets.UTF_8));
        assertThat(KerberosClusterSecrets.clusterFingerprint(target("kubeconfig", encoded, null))).isEqualTo(a);
        // Illisible, sans kubeconfig, autre cible : inconnue (null), donc « même cluster » par prudence.
        assertThat(KerberosClusterSecrets.clusterFingerprint(target("kubeconfig", "pas: [du yaml", null))).isNull();
        assertThat(KerberosClusterSecrets.clusterFingerprint(target("kubeconfig", null, null))).isNull();
        assertThat(KerberosClusterSecrets.clusterFingerprint(null)).isNull();
        assertThat(KerberosClusterSecrets.sameCluster(a, a)).isTrue();
        assertThat(KerberosClusterSecrets.sameCluster(a, b)).isFalse();
        assertThat(KerberosClusterSecrets.sameCluster(null, b)).isTrue();
        assertThat(KerberosClusterSecrets.sameCluster(a, null)).isTrue();
    }

    @Test
    @DisplayName("refus : un autre locataire sur le même (cluster, namespace) → ni compte ni nom ; le même locataire → le compte")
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

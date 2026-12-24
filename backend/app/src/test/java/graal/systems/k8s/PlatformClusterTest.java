package graal.systems.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2026-10-26: a target is on graal-api's cluster if its kubeconfig carries the certificate authority of the
 * pod's ServiceAccount. Otherwise (another cluster, or no authority): the workloads graal-api reaches there
 * are refused.
 */
class PlatformClusterTest {

    private static X509Certificate authority(String name) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        java.security.KeyPair keys = generator.generateKeyPair();
        org.bouncycastle.asn1.x500.X500Name subject = new org.bouncycastle.asn1.x500.X500Name("CN=" + name);
        Instant now = Instant.now();
        org.bouncycastle.cert.X509v3CertificateBuilder builder = new org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder(subject,
                java.math.BigInteger.ONE, Date.from(now.minusSeconds(60)), Date.from(now.plusSeconds(3600)), subject, keys.getPublic());
        return new org.bouncycastle.cert.jcajce.JcaX509CertificateConverter()
                .getCertificate(builder.build(new org.bouncycastle.operator.jcajce.JcaContentSignerBuilder("SHA256withRSA").build(keys.getPrivate())));
    }

    private static String pem(X509Certificate... certificates) throws Exception {
        StringBuilder out = new StringBuilder();
        for (X509Certificate certificate : certificates) {
            out.append("-----BEGIN CERTIFICATE-----\n")
                    .append(Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(certificate.getEncoded()))
                    .append("\n-----END CERTIFICATE-----\n");
        }
        return out.toString();
    }

    private static String kubeconfigData(String pem) {
        return Base64.getEncoder().encodeToString(pem.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("same authority: same cluster; other authority, none, or unreadable: another cluster")
    void sameAuthorityMeansSameCluster() throws Exception {
        X509Certificate platform = authority("kubernetes-ca");
        X509Certificate other = authority("other-cluster-ca");
        String platformPem = pem(platform);

        assertThat(PlatformCluster.sameAuthority(platformPem, kubeconfigData(pem(platform)))).isTrue();
        assertThat(PlatformCluster.sameAuthority(platformPem, kubeconfigData(pem(other, platform)))).as("bundle that contains it").isTrue();
        assertThat(PlatformCluster.sameAuthority(platformPem, kubeconfigData(pem(other)))).isFalse();
        assertThat(PlatformCluster.sameAuthority(platformPem, null)).as("insecure-skip-tls-verify: nothing to compare").isFalse();
        assertThat(PlatformCluster.sameAuthority(platformPem, "not base64!")).isFalse();
        assertThat(PlatformCluster.sameAuthority("", kubeconfigData(pem(platform)))).isFalse();
    }

    private static graal.systems.core.KubernetesTarget targetRef(String caPem) {
        String yaml = "apiVersion: v1\nkind: Config\nclusters:\n- name: c\n  cluster:\n    server: https://k8s.example.test:6443\n"
                + "    certificate-authority-data: " + kubeconfigData(caPem) + "\nusers:\n- name: u\n  user:\n    token: test-token\n"
                + "contexts:\n- name: c\n  context:\n    cluster: c\n    user: u\ncurrent-context: c\n";
        graal.systems.core.KubernetesTarget target = new graal.systems.core.KubernetesTarget();
        target.setMode("kubeconfig");
        target.setKubeconfig("base64:" + Base64.getEncoder().encodeToString(yaml.getBytes(StandardCharsets.UTF_8)));
        return target;
    }

    @Test
    @DisplayName("the factory: the ServiceAccount's ca.crt compared with the kubeconfig; in-cluster and graal-api outside a pod: yes")
    void factoryComparesWithTheServiceAccountAuthority(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        X509Certificate platform = authority("kubernetes-ca");
        X509Certificate other = authority("other-cluster-ca");
        String beforeValue = System.getProperty(DefaultKubernetesClientFactory.SERVICE_ACCOUNT_DIR_PROPERTY);
        try {
            System.setProperty(DefaultKubernetesClientFactory.SERVICE_ACCOUNT_DIR_PROPERTY, dir.toString());
            assertThat(new DefaultKubernetesClientFactory().isPlatformCluster(targetRef(pem(other)))).as("outside a pod: as before").isTrue();
            java.nio.file.Files.writeString(dir.resolve("ca.crt"), pem(platform));
            DefaultKubernetesClientFactory factory = new DefaultKubernetesClientFactory();
            assertThat(factory.isPlatformCluster(targetRef(pem(platform)))).isTrue();
            assertThat(factory.isPlatformCluster(targetRef(pem(other)))).isFalse();
            graal.systems.core.KubernetesTarget inCluster = new graal.systems.core.KubernetesTarget();
            inCluster.setMode(DefaultKubernetesClientFactory.IN_CLUSTER);
            assertThat(factory.isPlatformCluster(inCluster)).isTrue();
        } finally {
            if (beforeValue == null) {
                System.clearProperty(DefaultKubernetesClientFactory.SERVICE_ACCOUNT_DIR_PROPERTY);
            } else {
                System.setProperty(DefaultKubernetesClientFactory.SERVICE_ACCOUNT_DIR_PROPERTY, beforeValue);
            }
        }
    }
}

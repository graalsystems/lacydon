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
 * 2026-10-26 : une cible est sur le cluster de graal-api si son kubeconfig porte l'autorité de certification du
 * ServiceAccount du pod. Sinon (autre cluster, ou aucune autorité) : les charges que graal-api joint y sont refusées.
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
    @DisplayName("même autorité : même cluster ; autre autorité, aucune, ou illisible : un autre cluster")
    void sameAuthorityMeansSameCluster() throws Exception {
        X509Certificate platform = authority("kubernetes-ca");
        X509Certificate other = authority("autre-cluster-ca");
        String platformPem = pem(platform);

        assertThat(PlatformCluster.sameAuthority(platformPem, kubeconfigData(pem(platform)))).isTrue();
        assertThat(PlatformCluster.sameAuthority(platformPem, kubeconfigData(pem(other, platform)))).as("faisceau qui la contient").isTrue();
        assertThat(PlatformCluster.sameAuthority(platformPem, kubeconfigData(pem(other)))).isFalse();
        assertThat(PlatformCluster.sameAuthority(platformPem, null)).as("insecure-skip-tls-verify : rien à comparer").isFalse();
        assertThat(PlatformCluster.sameAuthority(platformPem, "pas du base64 !")).isFalse();
        assertThat(PlatformCluster.sameAuthority("", kubeconfigData(pem(platform)))).isFalse();
    }

    private static graal.systems.core.KubernetesTarget cible(String caPem) {
        String yaml = "apiVersion: v1\nkind: Config\nclusters:\n- name: c\n  cluster:\n    server: https://k8s.example.test:6443\n"
                + "    certificate-authority-data: " + kubeconfigData(caPem) + "\nusers:\n- name: u\n  user:\n    token: jeton-de-test\n"
                + "contexts:\n- name: c\n  context:\n    cluster: c\n    user: u\ncurrent-context: c\n";
        graal.systems.core.KubernetesTarget target = new graal.systems.core.KubernetesTarget();
        target.setMode("kubeconfig");
        target.setKubeconfig("base64:" + Base64.getEncoder().encodeToString(yaml.getBytes(StandardCharsets.UTF_8)));
        return target;
    }

    @Test
    @DisplayName("la fabrique : ca.crt du ServiceAccount comparé au kubeconfig ; in-cluster et graal-api hors d'un pod : oui")
    void factoryComparesWithTheServiceAccountAuthority(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        X509Certificate platform = authority("kubernetes-ca");
        X509Certificate other = authority("autre-cluster-ca");
        String avant = System.getProperty(DefaultKubernetesClientFactory.SERVICE_ACCOUNT_DIR_PROPERTY);
        try {
            System.setProperty(DefaultKubernetesClientFactory.SERVICE_ACCOUNT_DIR_PROPERTY, dir.toString());
            assertThat(new DefaultKubernetesClientFactory().isPlatformCluster(cible(pem(other)))).as("hors d'un pod : comme avant").isTrue();
            java.nio.file.Files.writeString(dir.resolve("ca.crt"), pem(platform));
            DefaultKubernetesClientFactory factory = new DefaultKubernetesClientFactory();
            assertThat(factory.isPlatformCluster(cible(pem(platform)))).isTrue();
            assertThat(factory.isPlatformCluster(cible(pem(other)))).isFalse();
            graal.systems.core.KubernetesTarget inCluster = new graal.systems.core.KubernetesTarget();
            inCluster.setMode(DefaultKubernetesClientFactory.IN_CLUSTER);
            assertThat(factory.isPlatformCluster(inCluster)).isTrue();
        } finally {
            if (avant == null) {
                System.clearProperty(DefaultKubernetesClientFactory.SERVICE_ACCOUNT_DIR_PROPERTY);
            } else {
                System.setProperty(DefaultKubernetesClientFactory.SERVICE_ACCOUNT_DIR_PROPERTY, avant);
            }
        }
    }
}

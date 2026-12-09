package graal.systems.system.scheduler.k8s;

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

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SelfSignedCertificateTest {

    @Test
    @DisplayName("namespace long (63 caractères) : le CN se replie sur le nom du Service, tous les noms restent en SAN")
    void aLongNamespaceStillGetsACertificate() throws Exception {
        // Measured on k3d on 2026-10-28: dw-<sig40>.graal-dwh-preuve-a6ded9.svc is 71 characters, and BouncyCastle
        // refused the commonName (RFC 5280 ub-common-name = 64): the dedicated engine could not be created at all.
        String name = KubernetesManagedSqlEngineSchedulerAdapter.resourceName("0b6c1f9e-3f5d-4c55-9e2a-6d1e0c3b7a11");
        String namespace = "n".repeat(63);
        List<String> names = KubernetesManagedSqlEngineSchedulerAdapter.dnsNames(name, namespace);
        assertThat(names.get(0).length()).isGreaterThan(SelfSignedCertificate.MAX_COMMON_NAME);

        SelfSignedCertificate generated = SelfSignedCertificate.generate(names, Instant.now());
        X509Certificate certificate = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(generated.certificatePem().getBytes(StandardCharsets.US_ASCII)));
        assertThat(certificate.getSubjectX500Principal().getName()).contains("CN=" + name);
        assertThat(certificate.getSubjectAlternativeNames().stream().map(l -> String.valueOf(l.get(1))).toList())
                .containsExactlyElementsOf(names);
        assertThat(certificate.getBasicConstraints()).isEqualTo(-1);
        assertThat(generated.toString()).doesNotContain("PRIVATE");
    }
}

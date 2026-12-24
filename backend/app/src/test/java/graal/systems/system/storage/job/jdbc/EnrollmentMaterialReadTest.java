// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.storage.job.jdbc;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An unreadable enrollment certificate or key reads as {@code null}, without raising
 * (R2dbcEnrollmentRepositoryAdapterImpl).
 */
class EnrollmentMaterialReadTest {

    static {
        if (java.security.Security.getProvider("BC") == null) {
            java.security.Security.addProvider(new org.bouncycastle.jce.provider.BouncyCastleProvider());
        }
    }

    @Test
    void readableMaterialIsRead() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair device = generator.generateKeyPair();
        Date now = new Date();
        org.bouncycastle.asn1.x500.X500Name name = new org.bouncycastle.asn1.x500.X500Name("CN=test");
        X509Certificate certificate = new org.bouncycastle.cert.jcajce.JcaX509CertificateConverter().getCertificate(
                new org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder(name, BigInteger.ONE, now, new Date(now.getTime() + 60_000), name, device.getPublic())
                        .build(new org.bouncycastle.operator.jcajce.JcaContentSignerBuilder("SHA256withECDSA").build(device.getPrivate())));
        KeyStore store = KeyStore.getInstance("PKCS12", "SUN");
        store.load(null, null);
        store.setCertificateEntry("device", certificate);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        store.store(out, "".toCharArray());

        assertThat(R2dbcEnrollmentRepositoryAdapterImpl.readCertificate("e", Base64.getEncoder().encodeToString(out.toByteArray())))
                .isEqualTo(certificate);
        assertThat(R2dbcEnrollmentRepositoryAdapterImpl.readPlatformKey("e", Base64.getEncoder().encodeToString(device.getPublic().getEncoded())))
                .isNotNull();
    }

    @Test
    void unreadableOrMissingMaterialIsNull() {
        for (String bad : new String[]{"not-a-certificate", "AAAA", "", null}) {
            assertThat(R2dbcEnrollmentRepositoryAdapterImpl.readCertificate("e", bad)).as("certificate %s", bad).isNull();
            assertThat(R2dbcEnrollmentRepositoryAdapterImpl.readPlatformKey("e", bad)).as("key %s", bad).isNull();
        }
    }
}

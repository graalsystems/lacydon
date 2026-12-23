package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.system.CryptoUtils;
import org.bouncycastle.asn1.ASN1Encoding;
import org.bouncycastle.asn1.DERBMPString;
import org.bouncycastle.asn1.pkcs.MacData;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.pkcs.Pfx;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.pkcs.PKCS12PfxPduBuilder;
import org.bouncycastle.pkcs.jcajce.JcaPKCS12SafeBagBuilder;
import org.bouncycastle.pkcs.jcajce.JcePKCS12MacCalculatorBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Provider;
import java.security.Security;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * The Snowflake driver (snowflake-jdbc) registered ITS shaded copy of BouncyCastle under the name
 * "BC" as early as its static initialization, if the name was free. That copy read
 * {@code net.snowflake.client.jdbc.internal.org.bouncycastle.pkcs12.max_it_count} (string relocated
 * by the shade), not {@code org.bouncycastle.pkcs12.max_it_count}: a PKCS#12 loaded "by name"
 * then escaped the iteration cap of the public route POST /devices.
 *
 * <p>Debt 11 (2026-10-03): snowflake-jdbc removed from the image; it came back on 2026-10-27 (ADR 0094). The
 * lesson remains: the name "BC" in the global registry belongs to nobody, any library can take it. This
 * test registers a FOREIGN provider there, with no service at all, and requires that the public route still
 * read a normal store (it does not go through the name) and quickly refuse a hostile store.</p>
 */
class DeviceEnrollmentShadedBouncyCastleTest {

    /** Far beyond the cap (100,000): without it, seconds of CPU per request. */
    static final int HOSTILE_ITERATIONS = 10_000_000;

    private static Provider previousBc;

    /** A "BC" that is not BouncyCastle and provides nothing. */
    static final class ForeignBc extends Provider {
        ForeignBc() {
            super(BouncyCastleProvider.PROVIDER_NAME, "0", "foreign provider named BC (test)");
        }
    }

    @BeforeAll
    static void foreignBcFirst() throws Exception {
        // The cap is set by the static initialization of DeviceManager.
        Class.forName(DeviceManager.class.getName());
        previousBc = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME);
        Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME);
        Security.addProvider(new ForeignBc());
    }

    @AfterAll
    static void restore() {
        Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME);
        if (previousBc != null) {
            Security.addProvider(previousBc);
        }
    }

    @Test
    @DisplayName("the global registry's 'BC' is the foreign provider")
    void bcIsForeign() {
        Provider bc = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME);
        assertThat(bc).isInstanceOf(ForeignBc.class);
        assertThat(bc).isNotInstanceOf(BouncyCastleProvider.class);
    }

    @Test
    @DisplayName("public route, foreign 'BC' registered: a PKCS#12 with 10,000,000 iterations is refused quickly; a normal one passes")
    void hostilePkcs12IsRefusedQuicklyEvenWithForeignBc() throws Exception {
        assertThat(System.getProperty(DeviceManager.PKCS12_MAX_ITERATIONS_PROPERTY)).isEqualTo(DeviceManager.PKCS12_MAX_ITERATIONS);
        X509Certificate certificate = selfSigned();

        assertThat(DeviceManager.readEnrollmentCertificate(pkcs12(certificate, 2048))).isEqualTo(certificate);

        byte[] hostile = withMacIterations(pkcs12(certificate, 2048), HOSTILE_ITERATIONS);
        assertTimeoutPreemptively(Duration.ofSeconds(2), () ->
                assertThatThrownBy(() -> DeviceManager.readEnrollmentCertificate(hostile))
                        .isInstanceOf(InternalException.class)
                        .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("ENROLLMENT_REFUSED")),
                "the iteration cap must refuse the store before any key derivation");
    }

    /** Disposable self-signed certificate, alias "device", without any secret. */
    static X509Certificate selfSigned() throws Exception {
        Provider bc = new BouncyCastleProvider();
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC", bc);
        generator.initialize(256);
        KeyPair keys = generator.generateKeyPair();
        X500Name name = new X500Name("CN=device-test");
        Date now = new Date();
        return new JcaX509CertificateConverter().setProvider(bc).getCertificate(
                new JcaX509v3CertificateBuilder(name, BigInteger.ONE, now, new Date(now.getTime() + 3_600_000L), name, keys.getPublic())
                        .build(new JcaContentSignerBuilder(CryptoUtils.SIGNATURE_ALGORITHM).setProvider(bc).build(keys.getPrivate())));
    }

    /**
     * Unencrypted PKCS#12, MAC with an empty password (the one the route expects), with the chosen number of
     * iterations.
     */
    static byte[] pkcs12(X509Certificate certificate, int iterations) throws Exception {
        JcaPKCS12SafeBagBuilder bag = new JcaPKCS12SafeBagBuilder(certificate);
        bag.addBagAttribute(PKCSObjectIdentifiers.pkcs_9_at_friendlyName, new DERBMPString(CryptoUtils.CERTIFICATE_NAME));
        PKCS12PfxPduBuilder pfx = new PKCS12PfxPduBuilder();
        pfx.addData(bag.build());
        return pfx.build(new JcePKCS12MacCalculatorBuilder().setProvider(new BouncyCastleProvider()).setIterationCount(iterations), new char[0])
                .getEncoded(ASN1Encoding.DER);
    }

    /**
     * The same store whose MacData announces {@code iterations}: really computing it would cost the
     * test what it costs the server. Without a cap, the server derives the key (slow) then rejects the MAC.
     */
    static byte[] withMacIterations(byte[] pkcs12, int iterations) throws Exception {
        Pfx pfx = Pfx.getInstance(pkcs12);
        MacData mac = pfx.getMacData();
        return new Pfx(pfx.getAuthSafe(), new MacData(mac.getMac(), mac.getSalt(), iterations)).getEncoded(ASN1Encoding.DER);
    }
}

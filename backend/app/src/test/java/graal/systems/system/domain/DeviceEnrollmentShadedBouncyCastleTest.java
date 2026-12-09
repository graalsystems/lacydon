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
 * Le pilote Snowflake (snowflake-jdbc) inscrivait SA copie ombrée de BouncyCastle sous le nom
 * « BC » dès son initialisation statique, si le nom était libre. Cette copie lisait
 * {@code net.snowflake.client.jdbc.internal.org.bouncycastle.pkcs12.max_it_count} (chaîne relogée
 * par le shade), pas {@code org.bouncycastle.pkcs12.max_it_count} : un PKCS#12 chargé « par nom »
 * échappait alors au plafond d'itérations de la route publique POST /devices.
 *
 * <p>Dette 11 (2026-10-03) : snowflake-jdbc retiré de l'image ; revenu le 2026-10-27 (ADR 0094). La leçon reste : le nom « BC »
 * du registre global n'appartient à personne, n'importe quelle bibliothèque peut l'occuper. Ce
 * test y inscrit un fournisseur ÉTRANGER, sans aucun service, et exige que la route publique lise
 * quand même un magasin normal (elle ne passe pas par le nom) et refuse vite un magasin hostile.</p>
 */
class DeviceEnrollmentShadedBouncyCastleTest {

    /** Bien au-delà du plafond (100 000) : sans lui, des secondes de CPU par requête. */
    static final int HOSTILE_ITERATIONS = 10_000_000;

    private static Provider previousBc;

    /** Un « BC » qui n'est pas BouncyCastle et ne fournit rien. */
    static final class ForeignBc extends Provider {
        ForeignBc() {
            super(BouncyCastleProvider.PROVIDER_NAME, "0", "fournisseur étranger nommé BC (test)");
        }
    }

    @BeforeAll
    static void foreignBcFirst() throws Exception {
        // Le plafond est posé par l'initialisation statique de DeviceManager.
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
    @DisplayName("« BC » du registre global est le fournisseur étranger")
    void bcIsForeign() {
        Provider bc = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME);
        assertThat(bc).isInstanceOf(ForeignBc.class);
        assertThat(bc).isNotInstanceOf(BouncyCastleProvider.class);
    }

    @Test
    @DisplayName("route publique, « BC » étranger inscrit : un PKCS#12 à 10 000 000 d'itérations est refusé vite ; un normal passe")
    void hostilePkcs12IsRefusedQuicklyEvenWithForeignBc() throws Exception {
        assertThat(System.getProperty(DeviceManager.PKCS12_MAX_ITERATIONS_PROPERTY)).isEqualTo(DeviceManager.PKCS12_MAX_ITERATIONS);
        X509Certificate certificate = selfSigned();

        assertThat(DeviceManager.readEnrollmentCertificate(pkcs12(certificate, 2048))).isEqualTo(certificate);

        byte[] hostile = withMacIterations(pkcs12(certificate, 2048), HOSTILE_ITERATIONS);
        assertTimeoutPreemptively(Duration.ofSeconds(2), () ->
                assertThatThrownBy(() -> DeviceManager.readEnrollmentCertificate(hostile))
                        .isInstanceOf(InternalException.class)
                        .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("ENROLLMENT_REFUSED")),
                "le plafond d'itérations doit refuser le magasin avant toute dérivation de clé");
    }

    /** Certificat auto-signé jetable, alias « device », sans aucun secret. */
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

    /** PKCS#12 non chiffré, MAC au mot de passe vide (celui qu'attend la route), au nombre d'itérations choisi. */
    static byte[] pkcs12(X509Certificate certificate, int iterations) throws Exception {
        JcaPKCS12SafeBagBuilder bag = new JcaPKCS12SafeBagBuilder(certificate);
        bag.addBagAttribute(PKCSObjectIdentifiers.pkcs_9_at_friendlyName, new DERBMPString(CryptoUtils.CERTIFICATE_NAME));
        PKCS12PfxPduBuilder pfx = new PKCS12PfxPduBuilder();
        pfx.addData(bag.build());
        return pfx.build(new JcePKCS12MacCalculatorBuilder().setProvider(new BouncyCastleProvider()).setIterationCount(iterations), new char[0])
                .getEncoded(ASN1Encoding.DER);
    }

    /**
     * Le même magasin dont le MacData annonce {@code iterations} : le calculer vraiment coûterait au
     * test ce qu'il coûte au serveur. Sans plafond, le serveur dérive la clé (lent) puis rejette le MAC.
     */
    static byte[] withMacIterations(byte[] pkcs12, int iterations) throws Exception {
        Pfx pfx = Pfx.getInstance(pkcs12);
        MacData mac = pfx.getMacData();
        return new Pfx(pfx.getAuthSafe(), new MacData(mac.getMac(), mac.getSalt(), iterations)).getEncoded(ASN1Encoding.DER);
    }
}

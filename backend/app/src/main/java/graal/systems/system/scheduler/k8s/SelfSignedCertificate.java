package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;

/**
 * The self-signed server certificate of a dedicated SQL engine (ADR 0100, lot 2). Trino authenticates a password only
 * on HTTPS (in HTTP it believes the {@code X-Trino-User} header, measured on k3d on 2026-09-30, deploy/graal trino.yaml),
 * and the tenant's namespace has no cert-manager Issuer of graal: graal-api generates the key pair, keeps the PUBLIC
 * certificate in the warehouse (graal-api pins it: chain and host name), and the private key only goes to the Secret of
 * the tenant's namespace. RSA 2048, {@code serverAuth}, not a CA, one SAN per name the Service answers to.
 *
 * <p>Not rotated: valid {@link #VALIDITY}. Renewing means recreating the warehouse (debt written in ADR 0100).</p>
 */
public record SelfSignedCertificate(String certificatePem, String privateKeyPem) {

    static final Duration VALIDITY = Duration.ofDays(825);

    private static final SecureRandom RANDOM = new SecureRandom();

    /** RFC 5280 upper bound of a commonName ({@code ub-common-name}); BouncyCastle refuses a longer one. */
    static final int MAX_COMMON_NAME = 64;

    /**
     * A certificate for {@code dnsNames}, all in the SAN (what clients check). The subject CN is the first name that fits
     * in {@link #MAX_COMMON_NAME} characters: {@code <service>.<namespace>.svc} does not when the namespace is long
     * (measured on k3d on 2026-10-28: 71 characters, generation refused), the bare Service name always does.
     */
    public static SelfSignedCertificate generate(List<String> dnsNames, Instant now) {
        return generate(dnsNames, now, false);
    }

    /**
     * {@code clientAuth} (ADR 0120, magasins gérés) : le certificat porte AUSSI {@code clientAuth}, parce que les membres
     * d'un cluster (pairs Qdrant en p2p TLS) se le présentent les uns aux autres en TLS MUTUEL, chacun vérifiant l'autre
     * contre ce même certificat. Sans lui, Qdrant 1.15.5 refuse le pair (« transport error », mesuré le 2026-11-14 ;
     * avec lui, trois pairs forment le cluster, un certificat auto-signé servant d'autorité à lui-même).
     */
    public static SelfSignedCertificate generate(List<String> dnsNames, Instant now, boolean clientAuth) {
        if (dnsNames == null || dnsNames.isEmpty()) {
            throw new IllegalArgumentException("a certificate needs at least one name");
        }
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048, RANDOM);
            KeyPair pair = generator.generateKeyPair();
            X500Name subject = subject(dnsNames);
            JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(subject, new BigInteger(127, RANDOM).add(BigInteger.ONE),
                    Date.from(now.minus(Duration.ofMinutes(5))), Date.from(now.plus(VALIDITY)), subject, pair.getPublic());
            builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
            builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyEncipherment));
            builder.addExtension(Extension.extendedKeyUsage, false, clientAuth
                    ? new ExtendedKeyUsage(new KeyPurposeId[]{KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth})
                    : new ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth));
            builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(
                    dnsNames.stream().map(n -> new GeneralName(GeneralName.dNSName, n)).toArray(GeneralName[]::new)));
            X509Certificate certificate = new JcaX509CertificateConverter()
                    .getCertificate(builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(pair.getPrivate())));
            return new SelfSignedCertificate(pem("CERTIFICATE", certificate.getEncoded()), pem("PRIVATE KEY", pair.getPrivate().getEncoded()));
        } catch (GeneralSecurityException | org.bouncycastle.operator.OperatorCreationException | java.io.IOException e) {
            throw new IllegalStateException("cannot generate the certificate of a dedicated SQL engine", e);
        }
    }

    /** Le sujet du certificat de {@code dnsNames} : {@code CN=<premier nom qui tient>,O=graal}. */
    static X500Name subject(List<String> dnsNames) {
        String commonName = dnsNames.stream().filter(n -> n.length() <= MAX_COMMON_NAME).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no name of the certificate fits in a commonName"));
        return new X500Name("CN=" + commonName + ",O=graal");
    }

    /**
     * Le sujet, en RFC 2253, tel que Java le lit sur le certificat ({@code X500Principal#getName()}) — ce que compare
     * {@code plugins.security.nodes_dn} d'OpenSearch (ADR 0120, lot 6) : les nœuds qui présentent CE certificat en
     * transport sont des membres du cluster. Calculé AVANT le certificat (le gabarit est rendu avec le modèle).
     */
    public static String subjectDn(List<String> dnsNames) {
        try {
            return new javax.security.auth.x500.X500Principal(subject(dnsNames).getEncoded()).getName();
        } catch (java.io.IOException e) {
            throw new IllegalStateException("cannot encode the subject of a certificate", e);
        }
    }

    /** The PEM keystore Trino reads ({@code http-server.https.keystore.path}): the private key, then the certificate. */
    public String keystorePem() {
        return this.privateKeyPem + this.certificatePem;
    }

    static String pem(String type, byte[] der) {
        String body = Base64.getMimeEncoder(64, "\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).encodeToString(der);
        return "-----BEGIN " + type + "-----\n" + body + "\n-----END " + type + "-----\n";
    }

    @Override
    public String toString() {
        // Never the private key in a log line.
        return "SelfSignedCertificate[certificate]";
    }
}

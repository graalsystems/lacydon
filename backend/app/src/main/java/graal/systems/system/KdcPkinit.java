package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.bouncycastle.asn1.ASN1Encodable;
import org.bouncycastle.asn1.ASN1EncodableVector;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.DERGeneralString;
import org.bouncycastle.asn1.DERSequence;
import org.bouncycastle.asn1.DERTaggedObject;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.X500NameBuilder;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.ECNamedCurveTable;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.jce.spec.ECNamedCurveParameterSpec;
import org.bouncycastle.operator.ContentSigner;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.SignatureException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPrivateKeySpec;
import java.security.spec.ECPublicKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The PKINIT authority of a MANAGED KDC (lot KG2a, ADR 0114 addendum of 2026-11-08): derived from the KDC's root key, like
 * everything else ({@link KdcKeys}), so nothing new is sealed and the KDC stays stateless. {@code runtime-images/kdc/
 * graal-kdc.sh} computes the SAME keys in the pod (openssl) when {@code GRAAL_KDC_PKINIT=1}; graal-api computes them to
 * sign the 5-minute certificates of the users (KG2b) and to hand out the anchor.
 *
 * <pre>
 * scalar(info)   = int(secret(info)) mod n (order of P-256), never zero
 * authority key  = scalar("pkinit-ca|" + REALM)      subject O=graal, OU=REALM, CN=graal-kdc PKINIT CA, serial 1
 * KDC key        = scalar("pkinit-kdc|" + REALM)     subject O=graal, OU=REALM, CN=krbtgt, serial 2,
 *                                                    EKU id-pkinit-KPKdc, SAN krbtgt/REALM@REALM (KRB5PrincipalName)
 * both valid from 2026-01-01T00:00:00Z to 9999-12-31T23:59:59Z
 * user           = EKU id-pkinit-KPClientAuth, SAN name@REALM, at most 5 minutes, random serial
 * </pre>
 *
 * <p>Signatures are DETERMINISTIC ECDSA (RFC 6979, BouncyCastle's {@code SHA256withECDDSA}): the authority and the KDC
 * certificate are the same bytes at every computation. The pod signs its own copies (randomised ECDSA, same subject, key
 * and key identifier): a client that anchors on graal-api's authority accepts the pod's KDC certificate, and the pod's
 * anchor accepts graal-api's user certificates — that is what the test against the real image proves.</p>
 *
 * <p>Pure computation, no global state (the BouncyCastle provider is an instance, never registered). Nothing here is
 * logged.</p>
 */
public final class KdcPkinit {

    /** id-pkinit-san (RFC 4556): the KRB5PrincipalName otherName. */
    public static final String ID_PKINIT_SAN = "1.3.6.1.5.2.2";
    /** id-pkinit-KPClientAuth. */
    public static final String ID_PKINIT_KP_CLIENT_AUTH = "1.3.6.1.5.2.3.4";
    /** id-pkinit-KPKdc. */
    public static final String ID_PKINIT_KP_KDC = "1.3.6.1.5.2.3.5";
    /** The longest validity of a user certificate. */
    public static final Duration MAX_CLIENT_VALIDITY = Duration.ofMinutes(5);
    /** A user certificate starts this much before its issuance (clocks of graal-api and of the KDC). */
    static final Duration CLOCK_SKEW = Duration.ofMinutes(1);
    static final Instant NOT_BEFORE = Instant.parse("2026-01-01T00:00:00Z");
    static final Instant NOT_AFTER = Instant.parse("9999-12-31T23:59:59Z");
    /** The order n of P-256 (the same constant as P256_N of graal-kdc.sh). */
    static final BigInteger P256_N = new BigInteger("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551", 16);
    static final int NT_PRINCIPAL = 1;
    static final int NT_SRV_INST = 2;

    /** A user principal: one component, the rule of the addendum (normalised preferred_username). */
    private static final Pattern USER = Pattern.compile("^[a-z][a-z0-9._-]{0,63}$");
    private static final Pattern REALM = Pattern.compile("^[A-Z0-9][A-Z0-9.-]{0,62}$");
    private static final String SIGNATURE = "SHA256withECDDSA";
    private static final BouncyCastleProvider BC = new BouncyCastleProvider();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String root;

    /** {@code root}: the 64-hex root key of the KDC (checked by {@link KdcKeys#secret}). */
    public KdcPkinit(String root) {
        KdcKeys.secret(root, "check");
        this.root = root;
    }

    // --- derivation ----------------------------------------------------------------------------------------------------

    /** {@code v mod n}, refused when zero (probability 2^-256): the {@code reduce256} of graal-kdc.sh. */
    static BigInteger reduce(BigInteger v) {
        BigInteger d = v.mod(P256_N);
        if (d.signum() == 0) {
            throw new IllegalStateException("null PKINIT scalar");
        }
        return d;
    }

    BigInteger scalar(String info) {
        return reduce(new BigInteger(1, HexFormat.of().parseHex(KdcKeys.secret(this.root, info))));
    }

    /** The key pair of the scalar d on P-256: Q = d·G (BouncyCastle's arithmetic), keys of the JDK. */
    static KeyPair keyPair(BigInteger d) {
        try {
            AlgorithmParameters parameters = AlgorithmParameters.getInstance("EC");
            parameters.init(new ECGenParameterSpec("secp256r1"));
            ECParameterSpec spec = parameters.getParameterSpec(ECParameterSpec.class);
            ECNamedCurveParameterSpec curve = ECNamedCurveTable.getParameterSpec("secp256r1");
            org.bouncycastle.math.ec.ECPoint q = curve.getG().multiply(d).normalize();
            KeyFactory factory = KeyFactory.getInstance("EC");
            PublicKey publicKey = factory.generatePublic(new ECPublicKeySpec(
                    new ECPoint(q.getAffineXCoord().toBigInteger(), q.getAffineYCoord().toBigInteger()), spec));
            PrivateKey privateKey = factory.generatePrivate(new ECPrivateKeySpec(d, spec));
            return new KeyPair(publicKey, privateKey);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("P-256", e);
        }
    }

    KeyPair authorityKeys(String realm) {
        return keyPair(scalar("pkinit-ca|" + checkRealm(realm)));
    }

    KeyPair kdcKeys(String realm) {
        return keyPair(scalar("pkinit-kdc|" + checkRealm(realm)));
    }

    static X500Name subject(String realm, String commonName) {
        return new X500NameBuilder(BCStyle.INSTANCE)
                .addRDN(BCStyle.O, "graal")
                .addRDN(BCStyle.OU, realm)
                .addRDN(BCStyle.CN, commonName)
                .build();
    }

    static X500Name authoritySubject(String realm) {
        return subject(realm, "graal-kdc PKINIT CA");
    }

    // --- certificates --------------------------------------------------------------------------------------------------

    /** The anchor of the realm: self-signed, CA:TRUE, the same bytes at every call. */
    public X509Certificate authority(String realm) {
        KeyPair ca = authorityKeys(realm);
        try {
            X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(authoritySubject(realm), BigInteger.ONE,
                    Date.from(NOT_BEFORE), Date.from(NOT_AFTER), authoritySubject(realm), ca.getPublic());
            JcaX509ExtensionUtils utils = new JcaX509ExtensionUtils();
            builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
            builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
            builder.addExtension(Extension.subjectKeyIdentifier, false, utils.createSubjectKeyIdentifier(ca.getPublic()));
            return sign(builder, ca.getPrivate());
        } catch (GeneralSecurityException | java.io.IOException e) {
            throw new IllegalStateException("PKINIT authority", e);
        }
    }

    /** {@link #authority} in PEM, what a client puts in {@code X509_anchors} (KG2b: client-config). */
    public String authorityPem(String realm) {
        return pem(authority(realm));
    }

    /** The certificate of the KDC (the pod signs its own, same key): EKU id-pkinit-KPKdc, SAN krbtgt/REALM@REALM. */
    public X509Certificate kdcCertificate(String realm) {
        KeyPair kdc = kdcKeys(realm);
        return certificate(realm, BigInteger.TWO, NOT_BEFORE, NOT_AFTER, "krbtgt", kdc.getPublic(),
                List.of("krbtgt", realm), NT_SRV_INST, ID_PKINIT_KP_KDC);
    }

    /** The public key of the KDC (the pod's certificate must carry it). */
    public PublicKey kdcPublicKey(String realm) {
        return kdcKeys(realm).getPublic();
    }

    /**
     * The certificate of a USER (lot KG2): the client's public key, EKU id-pkinit-KPClientAuth, SAN {@code name@realm}
     * (NT-PRINCIPAL), from one minute before now to {@code validity} after (at most {@link #MAX_CLIENT_VALIDITY}). A run or service
     * principal (two components) is refused here, and the KDC refuses any certificate for them anyway.
     */
    public X509Certificate issueClientCertificate(PublicKey publicKey, String principal, String realm, Duration validity) {
        return issueClientCertificate(publicKey, principal, realm, validity, Instant.now());
    }

    X509Certificate issueClientCertificate(PublicKey publicKey, String principal, String realm, Duration validity, Instant now) {
        if (principal == null || !USER.matcher(principal).matches()) {
            throw new IllegalArgumentException("a user principal is one component matching ^[a-z][a-z0-9._-]{0,63}$");
        }
        if (validity == null || validity.isNegative() || validity.isZero() || validity.compareTo(MAX_CLIENT_VALIDITY) > 0) {
            throw new IllegalArgumentException("the validity of a user certificate is at most " + MAX_CLIENT_VALIDITY);
        }
        checkClientKey(publicKey);
        return clientCertificate(publicKey, principal, realm, now.minus(CLOCK_SKEW), now.plus(validity));
    }

    /** Without the rules of a USER: the test proves with it that the KDC refuses a certificate for a run principal. */
    X509Certificate clientCertificate(PublicKey publicKey, String name, String realm, Instant notBefore, Instant notAfter) {
        return certificate(realm, new BigInteger(127, RANDOM).setBit(126), notBefore, notAfter, name, publicKey,
                List.of(name.split("/")), NT_PRINCIPAL, ID_PKINIT_KP_CLIENT_AUTH);
    }

    static void checkClientKey(PublicKey key) {
        if (key instanceof ECPublicKey ec && ec.getParams().getCurve().getField().getFieldSize() >= 256) {
            return;
        }
        if (key instanceof RSAPublicKey rsa && rsa.getModulus().bitLength() >= 2048) {
            return;
        }
        throw new IllegalArgumentException("the client key is EC (P-256 or more) or RSA (2048 bits or more)");
    }

    private X509Certificate certificate(String realm, BigInteger serial, Instant notBefore, Instant notAfter, String commonName,
                                        PublicKey subjectKey, List<String> components, int nameType, String purpose) {
        KeyPair ca = authorityKeys(realm);
        try {
            X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(authoritySubject(realm), serial,
                    Date.from(notBefore), Date.from(notAfter), subject(realm, commonName), subjectKey);
            JcaX509ExtensionUtils utils = new JcaX509ExtensionUtils();
            builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
            builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature));
            builder.addExtension(Extension.extendedKeyUsage, false,
                    new ExtendedKeyUsage(KeyPurposeId.getInstance(new ASN1ObjectIdentifier(purpose))));
            builder.addExtension(Extension.subjectKeyIdentifier, false, utils.createSubjectKeyIdentifier(subjectKey));
            builder.addExtension(Extension.authorityKeyIdentifier, false, utils.createAuthorityKeyIdentifier(ca.getPublic()));
            builder.addExtension(Extension.subjectAlternativeName, false,
                    new GeneralNames(principalName(realm, components, nameType)));
            return sign(builder, ca.getPrivate());
        } catch (GeneralSecurityException | java.io.IOException e) {
            throw new IllegalStateException("PKINIT certificate", e);
        }
    }

    /**
     * {@code otherName id-pkinit-san KRB5PrincipalName}: SEQUENCE { realm [0] GeneralString, principalName [1] SEQUENCE {
     * name-type [0] INTEGER, name-string [1] SEQUENCE OF GeneralString } } (RFC 4556 §3.2.2), explicit tags.
     */
    static GeneralName principalName(String realm, List<String> components, int nameType) {
        ASN1EncodableVector names = new ASN1EncodableVector();
        for (String component : components) {
            names.add(new DERGeneralString(component));
        }
        DERSequence principal = new DERSequence(new ASN1Encodable[]{
                new DERTaggedObject(true, 0, new ASN1Integer(nameType)),
                new DERTaggedObject(true, 1, new DERSequence(names))});
        DERSequence krb5 = new DERSequence(new ASN1Encodable[]{
                new DERTaggedObject(true, 0, new DERGeneralString(realm)),
                new DERTaggedObject(true, 1, principal)});
        return new GeneralName(GeneralName.otherName, new DERSequence(new ASN1Encodable[]{
                new ASN1ObjectIdentifier(ID_PKINIT_SAN), new DERTaggedObject(true, 0, krb5)}));
    }

    /**
     * Deterministic ECDSA (RFC 6979): BouncyCastle's {@code SHA256withECDDSA} signs, the certificate names the ordinary
     * {@code ecdsa-with-SHA256} (a verifier cannot tell, and need not: the signature is a valid ECDSA one). The algorithm
     * finder of the operator API does not know the deterministic name, hence this signer.
     */
    private static X509Certificate sign(X509v3CertificateBuilder builder, PrivateKey key) throws GeneralSecurityException {
        Signature signature = Signature.getInstance(SIGNATURE, BC);
        signature.initSign(key);
        ByteArrayOutputStream tbs = new ByteArrayOutputStream();
        ContentSigner signer = new ContentSigner() {
            @Override
            public AlgorithmIdentifier getAlgorithmIdentifier() {
                return new AlgorithmIdentifier(X9ObjectIdentifiers.ecdsa_with_SHA256);
            }

            @Override
            public OutputStream getOutputStream() {
                return tbs;
            }

            @Override
            public byte[] getSignature() {
                try {
                    signature.update(tbs.toByteArray());
                    return signature.sign();
                } catch (SignatureException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        return new JcaX509CertificateConverter().setProvider(BC).getCertificate(builder.build(signer));
    }

    public static String pem(X509Certificate certificate) {
        try {
            return "-----BEGIN CERTIFICATE-----\n"
                    + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(certificate.getEncoded())
                    + "\n-----END CERTIFICATE-----\n";
        } catch (CertificateEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String checkRealm(String realm) {
        if (realm == null || !REALM.matcher(realm).matches()) {
            throw new IllegalArgumentException("invalid realm");
        }
        return realm;
    }
}

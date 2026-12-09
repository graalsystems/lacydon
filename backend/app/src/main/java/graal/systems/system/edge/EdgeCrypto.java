package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.CryptoUtils;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.sec.SECObjectIdentifiers;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Les primitives du protocole edge v1 (devices/protocole-v1.md §3 et §5) : ECDSA P-256/SHA-256 en DER,
 * {@code kid} = 16 premiers caractères hex du SHA-256 de la clé publique (SubjectPublicKeyInfo DER).
 *
 * <p>Le {@code kid} est calculé sur la forme CANONIQUE de la clé (courbe NOMMÉE secp256r1, point non
 * compressé) : c'est celle qu'écrit la bibliothèque {@code cryptography} de l'agent, et une clé
 * BouncyCastle peut s'encoder avec des paramètres explicites — un autre DER, donc un autre {@code kid}.</p>
 */
public final class EdgeCrypto {

    /** {@code GRAAL-EDGE-MQTT-V1} : le préfixe signé du jeton broker (§5). */
    public static final String TOKEN_SIGNED_PREFIX = "GRAAL-EDGE-MQTT-V1";

    private EdgeCrypto() {
    }

    /** La clé est-elle une clé EC sur P-256 ? */
    public static boolean isP256(PublicKey key) {
        try {
            canonicalSpki(key);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * Le SubjectPublicKeyInfo DER canonique d'une clé P-256 : {@code id-ecPublicKey}, courbe nommée
     * {@code secp256r1}, point non compressé.
     *
     * @throws IllegalArgumentException une clé qui n'est pas une clé EC P-256
     */
    public static byte[] canonicalSpki(PublicKey key) {
        if (!(key instanceof ECPublicKey ec)) {
            throw new IllegalArgumentException("an EC public key is expected");
        }
        // P-256 : n = FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551, cofacteur 1.
        BigInteger order = ec.getParams().getOrder();
        if (!P256_ORDER.equals(order) || ec.getParams().getCofactor() != 1
                || ec.getParams().getCurve().getField().getFieldSize() != 256) {
            throw new IllegalArgumentException("the key is not on the P-256 curve");
        }
        byte[] point = new byte[65];
        point[0] = 0x04;
        copy32(ec.getW().getAffineX(), point, 1);
        copy32(ec.getW().getAffineY(), point, 33);
        try {
            return new SubjectPublicKeyInfo(
                    new AlgorithmIdentifier(X9ObjectIdentifiers.id_ecPublicKey, SECObjectIdentifiers.secp256r1),
                    point).getEncoded("DER");
        } catch (IOException e) {
            throw new IllegalArgumentException("unencodable public key", e);
        }
    }

    private static final BigInteger P256_ORDER = new BigInteger(
            "FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16);

    private static void copy32(BigInteger value, byte[] out, int offset) {
        byte[] raw = value.toByteArray();
        int start = Math.max(0, raw.length - 32);
        int length = raw.length - start;
        System.arraycopy(raw, start, out, offset + 32 - length, length);
    }

    /** Une SubjectPublicKeyInfo qui désigne EXPLICITEMENT la courbe nommée secp256r1 (refus d'une courbe à paramètres explicites). */
    public static boolean isNamedP256(SubjectPublicKeyInfo info) {
        if (info == null || !X9ObjectIdentifiers.id_ecPublicKey.equals(info.getAlgorithm().getAlgorithm())) {
            return false;
        }
        return info.getAlgorithm().getParameters() instanceof ASN1ObjectIdentifier curve
                && SECObjectIdentifiers.secp256r1.equals(curve);
    }

    /** La clé publique Java d'un DER SubjectPublicKeyInfo (BouncyCastle privé, comme les devices de l'ADR 0027). */
    public static PublicKey publicKey(byte[] spki) throws GeneralSecurityException {
        return KeyFactory.getInstance(CryptoUtils.ALGORITHM, CryptoUtils.BOUNCY_CASTLE).generatePublic(new X509EncodedKeySpec(spki));
    }

    /** {@code kid} (§3) : 16 premiers caractères hex du SHA-256 du SubjectPublicKeyInfo canonique. */
    public static String kid(PublicKey key) {
        return HexFormat.of().formatHex(sha256(canonicalSpki(key))).substring(0, 16);
    }

    /** La clé publique en PEM ({@code BEGIN PUBLIC KEY}), forme canonique. */
    public static String toPem(PublicKey key) {
        String body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(canonicalSpki(key));
        return "-----BEGIN PUBLIC KEY-----\n" + body + "\n-----END PUBLIC KEY-----\n";
    }

    public static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Signature ECDSA P-256/SHA-256, encodée DER (§3). */
    public static byte[] sign(PrivateKey key, byte[] data) {
        try {
            Signature signature = Signature.getInstance(CryptoUtils.SIGNATURE_ALGORITHM, CryptoUtils.BOUNCY_CASTLE);
            signature.initSign(key);
            signature.update(data);
            return signature.sign();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("edge signature failed", e);
        }
    }

    /** Vérifie une signature DER ; toute signature illisible est fausse (jamais une exception). */
    public static boolean verify(PublicKey key, byte[] data, byte[] signature) {
        if (key == null || data == null || signature == null) {
            return false;
        }
        try {
            Signature verifier = Signature.getInstance(CryptoUtils.SIGNATURE_ALGORITHM, CryptoUtils.BOUNCY_CASTLE);
            verifier.initVerify(key);
            verifier.update(data);
            return verifier.verify(signature);
        } catch (GeneralSecurityException | RuntimeException e) {
            return false;
        }
    }
}

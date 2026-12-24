package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.CryptoUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.jce.ECNamedCurveTable;
import org.bouncycastle.jce.spec.ECNamedCurveParameterSpec;
import org.bouncycastle.math.ec.ECPoint;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The PLATFORM's key that signs edge commands ({@code GRAAL_EDGE_SIGNING_KEY}, PEM EC P-256,
 * property {@code graal.edge.signing-key}) and the public keys still listed for rotation
 * ({@code graal.edge.previous-public-keys}).
 *
 * <p>Absent or unreadable: agent mode is DISABLED and says so ({@link #refusal()}), never a 500 or a
 * refused startup — a graal without an edge site does not have to carry one.</p>
 */
@Slf4j
public final class EdgeKeys {

    private final PrivateKey privateKey;
    private final PublicKey publicKey;
    private final String kid;
    private final List<PublicKey> previous;
    private final String refusal;
    private final byte[] codeKey;
    /**
     * The key that ENDORSES the key list ({@code GRAAL_EDGE_ENDORSING_KEY}, protocol v1 §3.1): during
     * a rotation, the old private key, which devices already approve. It NEVER signs a
     * command. Absent: the current key signs the list.
     */
    private final PrivateKey endorsingKey;
    private final PublicKey endorsingPublicKey;

    private EdgeKeys(PrivateKey privateKey, PublicKey publicKey, List<PublicKey> previous, String refusal) {
        this(privateKey, publicKey, previous, refusal, null, null);
    }

    private EdgeKeys(PrivateKey privateKey, PublicKey publicKey, List<PublicKey> previous, String refusal,
                     PrivateKey endorsingKey, PublicKey endorsingPublicKey) {
        this.privateKey = privateKey;
        this.publicKey = publicKey;
        this.kid = publicKey == null ? null : EdgeCrypto.kid(publicKey);
        this.previous = previous;
        this.refusal = refusal;
        this.endorsingKey = endorsingKey;
        this.endorsingPublicKey = endorsingPublicKey;
        // The digest of enrollment codes (HMAC): a key DERIVED from the private key, never in the database.
        // A reader of the database cannot replay the 32^8 codes offline without it.
        this.codeKey = privateKey == null ? null
                : EdgeCrypto.sha256(concat("graal-edge-enrollment-code-v1\n".getBytes(StandardCharsets.UTF_8), privateKey.getEncoded()));
    }

    /** No key: agent mode is disabled, with this reason. */
    public static EdgeKeys disabled(String reason) {
        return new EdgeKeys(null, null, List.of(), reason);
    }

    /** A key already in memory (tests, tooling). */
    public static EdgeKeys of(PrivateKey privateKey) {
        try {
            return new EdgeKeys(privateKey, derivePublicKey(privateKey), List.of(), null);
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /**
     * @param pem         the private key PEM (PKCS#8 or SEC1); the literal {@code \n}s of an environment
     *                    variable are accepted
     * @param previousPem public key PEMs still listed by {@code GET /edge/keys}
     */
    public static EdgeKeys load(String pem, List<String> previousPem) {
        return load(pem, previousPem, null);
    }

    /**
     * @param endorsingPem the private key PEM that signs the list of {@code GET /edge/keys} (§3.1), optional;
     *                     unreadable or not P-256: ignored (ERROR), the current key signs the list
     */
    public static EdgeKeys load(String pem, List<String> previousPem, String endorsingPem) {
        return load(pem, previousPem, endorsingPem, false);
    }

    /**
     * @param endorsingRevoked true after a LEAK of the old key (edge protocol v1 §3.1, "Leak of A"): it still
     *                         signs the list — devices only learn of it from that — but no longer appears in it, nor
     *                         verifies anything: the list {new} removes it from the devices' keyring on their next
     *                         read
     */
    public static EdgeKeys load(String pem, List<String> previousPem, String endorsingPem, boolean endorsingRevoked) {
        EdgeKeys keys = loadSigning(pem, previousPem);
        if (!keys.active()) {
            return keys;
        }
        if (StringUtils.isBlank(endorsingPem) || "<no value>".equals(endorsingPem.trim())) {
            if (endorsingRevoked) {
                // No key removes the leaked key from the devices' keyring: the list signed by the current one
                // is not approved by devices enrolled before the rotation. Nothing more is listed.
                log.error("Edge: graal.edge.endorsing-key-revoked=true WITHOUT graal.edge.endorsing-key (GRAAL_EDGE_ENDORSING_KEY) — "
                        + "devices enrolled before the rotation will not learn the new key; set the old private key "
                        + "or remove the flag once the devices are re-enrolled");
            }
            return keys;
        }
        try {
            PrivateKey endorsing = parsePrivateKey(unescape(endorsingPem));
            PublicKey endorsingPublic = derivePublicKey(endorsing);
            if (EdgeCrypto.kid(endorsingPublic).equals(keys.kid)) {
                if (endorsingRevoked) {
                    // The key declared leaked is the one that signs commands: nothing safe can go out.
                    log.error("Edge: graal.edge.endorsing-key-revoked=true and the endorsing key IS the current key ({}) — "
                            + "agent mode disabled: set a new GRAAL_EDGE_SIGNING_KEY", keys.kid);
                    return disabled("endorsing key revoked but equals the signing key (" + keys.kid + ")");
                }
                return keys;
            }
            // The endorsing key stays LISTED: devices already approve it, and the commands it signed
            // before the rotation still verify.
            // Except after a leak (endorsingRevoked): it must no longer make anything verify, not even an old listing.
            List<PublicKey> previous = new ArrayList<>(keys.previous);
            if (endorsingRevoked) {
                previous.removeIf(k -> EdgeCrypto.kid(k).equals(EdgeCrypto.kid(endorsingPublic)));
            } else if (previous.stream().noneMatch(k -> EdgeCrypto.kid(k).equals(EdgeCrypto.kid(endorsingPublic)))) {
                previous.add(endorsingPublic);
            }
            return new EdgeKeys(keys.privateKey, keys.publicKey, Collections.unmodifiableList(previous), null, endorsing, endorsingPublic);
        } catch (GeneralSecurityException | RuntimeException e) {
            // Never the value: it is a secret. The list stays signed by the current key.
            log.error("Edge: graal.edge.endorsing-key (GRAAL_EDGE_ENDORSING_KEY) unreadable, ignored{} — the key list is signed "
                    + "by the current key, which devices enrolled before the rotation do not trust ({}: {})",
                    endorsingRevoked ? " (revoked: also remove its public key from graal.edge.previous-public-keys)" : "",
                    e.getClass().getSimpleName(), e.getMessage());
            return keys;
        }
    }

    private static EdgeKeys loadSigning(String pem, List<String> previousPem) {
        if (StringUtils.isBlank(pem) || "<no value>".equals(pem.trim())) {
            return disabled("no platform signing key (graal.edge.signing-key, GRAAL_EDGE_SIGNING_KEY)");
        }
        try {
            PrivateKey privateKey = parsePrivateKey(unescape(pem));
            PublicKey publicKey = derivePublicKey(privateKey);
            List<PublicKey> previous = new ArrayList<>();
            for (String p : previousPem == null ? List.<String>of() : previousPem) {
                if (StringUtils.isNotBlank(p)) {
                    try {
                        PublicKey key = parsePublicKey(unescape(p));
                        if (!EdgeCrypto.kid(key).equals(EdgeCrypto.kid(publicKey))) {
                            previous.add(key);
                        }
                    } catch (GeneralSecurityException | RuntimeException e) {
                        log.warn("Edge: a public key of graal.edge.previous-public-keys is unreadable, ignored ({})", e.getMessage());
                    }
                }
            }
            return new EdgeKeys(privateKey, publicKey, Collections.unmodifiableList(previous), null);
        } catch (GeneralSecurityException | RuntimeException e) {
            // Never the value in the log: it is a secret.
            return disabled("unreadable platform signing key (" + e.getClass().getSimpleName() + ": " + e.getMessage()
                    + ") — a PEM EC P-256 private key is expected in GRAAL_EDGE_SIGNING_KEY");
        }
    }

    static String unescape(String pem) {
        String value = pem.trim();
        if (!value.contains("\n") && value.contains("\\n")) {
            value = value.replace("\\n", "\n");
        }
        return value;
    }

    static PrivateKey parsePrivateKey(String pem) throws GeneralSecurityException {
        try (PEMParser parser = new PEMParser(new StringReader(pem))) {
            Object object = parser.readObject();
            JcaPEMKeyConverter converter = new JcaPEMKeyConverter().setProvider(CryptoUtils.BOUNCY_CASTLE);
            PrivateKey key;
            if (object instanceof PEMKeyPair pair) {
                key = converter.getPrivateKey(pair.getPrivateKeyInfo());
            } else if (object instanceof PrivateKeyInfo info) {
                key = converter.getPrivateKey(info);
            } else {
                throw new GeneralSecurityException("no PEM private key found");
            }
            if (!(key instanceof org.bouncycastle.jce.interfaces.ECPrivateKey)) {
                throw new GeneralSecurityException("the platform signing key must be an EC key");
            }
            return key;
        } catch (java.io.IOException e) {
            throw new GeneralSecurityException("unreadable PEM", e);
        }
    }

    static PublicKey parsePublicKey(String pem) throws GeneralSecurityException {
        try (PEMParser parser = new PEMParser(new StringReader(pem))) {
            Object object = parser.readObject();
            if (!(object instanceof org.bouncycastle.asn1.x509.SubjectPublicKeyInfo info) || !EdgeCrypto.isNamedP256(info)) {
                throw new GeneralSecurityException("a PEM EC P-256 public key is expected");
            }
            return EdgeCrypto.publicKey(info.getEncoded());
        } catch (java.io.IOException e) {
            throw new GeneralSecurityException("unreadable PEM", e);
        }
    }

    /** Q = d·G on P-256, encoded on the NAMED curve (the {@code kid} and the returned PEM depend on it). */
    static PublicKey derivePublicKey(PrivateKey privateKey) throws GeneralSecurityException {
        java.math.BigInteger d;
        if (privateKey instanceof org.bouncycastle.jce.interfaces.ECPrivateKey bc) {
            ECNamedCurveParameterSpec p256 = ECNamedCurveTable.getParameterSpec("secp256r1");
            if (bc.getParameters() == null || !bc.getParameters().getCurve().equals(p256.getCurve())
                    || !bc.getParameters().getG().equals(p256.getG())) {
                throw new GeneralSecurityException("the platform signing key must be on the P-256 curve");
            }
            d = bc.getD();
        } else if (privateKey instanceof java.security.interfaces.ECPrivateKey jdk) {
            if (jdk.getParams().getCurve().getField().getFieldSize() != 256) {
                throw new GeneralSecurityException("the platform signing key must be on the P-256 curve");
            }
            d = jdk.getS();
        } else {
            throw new GeneralSecurityException("the platform signing key must be an EC key");
        }
        ECNamedCurveParameterSpec p256 = ECNamedCurveTable.getParameterSpec("secp256r1");
        ECPoint q = p256.getG().multiply(d).normalize();
        PublicKey key = KeyFactory.getInstance(CryptoUtils.ALGORITHM, CryptoUtils.BOUNCY_CASTLE)
                .generatePublic(new org.bouncycastle.jce.spec.ECPublicKeySpec(q, p256));
        return EdgeCrypto.publicKey(EdgeCrypto.canonicalSpki(key));
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    /** Is agent mode usable? */
    public boolean active() {
        return this.privateKey != null;
    }

    /** Why agent mode is disabled, empty if it is not. */
    public Optional<String> refusal() {
        return Optional.ofNullable(this.refusal);
    }

    public String kid() {
        return this.kid;
    }

    public PublicKey publicKey() {
        return this.publicKey;
    }

    public String publicKeyPem() {
        return this.publicKey == null ? null : EdgeCrypto.toPem(this.publicKey);
    }

    /** Signs bytes with the platform's key; only call if {@link #active()}. */
    public byte[] sign(byte[] data) {
        if (this.privateKey == null) {
            throw new IllegalStateException("edge disabled: " + this.refusal);
        }
        return EdgeCrypto.sign(this.privateKey, data);
    }

    /** {@code GET /edge/keys}: the current key first, then the previous ones. */
    public List<Map<String, String>> listing() {
        List<Map<String, String>> keys = new ArrayList<>();
        if (this.publicKey != null) {
            keys.add(entry(this.publicKey));
        }
        for (PublicKey key : this.previous) {
            keys.add(entry(key));
        }
        return keys;
    }

    /** Is the key that endorses the list declared leaked (signs the list without appearing in it)? */
    public boolean endorsingRevoked() {
        return this.endorsingPublicKey != null && this.previous.stream()
                .noneMatch(k -> EdgeCrypto.kid(k).equals(EdgeCrypto.kid(this.endorsingPublicKey)));
    }

    /** The {@code kid} of the key that signs the list (§3.1): the endorsing one, otherwise the current one. */
    public String listSignerKid() {
        return this.endorsingPublicKey != null ? EdgeCrypto.kid(this.endorsingPublicKey) : this.kid;
    }

    /**
     * {@code GET /edge/keys} (protocol v1 §3.1): a §3 envelope whose message has {@code kind: keys}
     * and carries the COMPLETE list; signed by the endorsing key, otherwise by the current one (a
     * command is never signed by the endorsing key). The signed JSON bytes are those of {@code payload}.
     */
    public EdgeEnvelope signedListing(String id, java.time.Instant at) {
        if (this.privateKey == null) {
            throw new IllegalStateException("edge disabled: " + this.refusal);
        }
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("v", EdgeMessages.VERSION);
        message.put("id", id);
        message.put("kind", KIND_KEYS);
        message.put("at", at.toEpochMilli());
        message.put("body", Map.of("keys", listing()));
        byte[] payload = EdgeJson.write(message);
        PrivateKey signer = this.endorsingKey != null ? this.endorsingKey : this.privateKey;
        return new EdgeEnvelope(payload, EdgeCrypto.sign(signer, payload), listSignerKid());
    }

    /** The {@code kind} of the key list message (§3.1). */
    public static final String KIND_KEYS = "keys";

    private static Map<String, String> entry(PublicKey key) {
        Map<String, String> entry = new LinkedHashMap<>();
        entry.put("kid", EdgeCrypto.kid(key));
        entry.put("public_key_pem", EdgeCrypto.toPem(key));
        return entry;
    }

    /** The digest (HMAC-SHA256, hex) of a normalized enrollment code; the only form stored. */
    public String codeDigest(String normalizedCode) {
        if (this.codeKey == null) {
            throw new IllegalStateException("edge disabled: " + this.refusal);
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(this.codeKey, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(normalizedCode.getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
